package com.asbridge

import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * 本地桥接：
 * - /v1/responses：上游 chat 流式 → 客户端 responses 流式（支持 tool_calls）
 * - 其它路径：透传（透传前清洗 tools 空 enum）
 * - Authorization 优先透传客户端
 * - 可配置哪些 model 需要 responses→chat 协议转换（不改模型名）
 */
class BridgeHttpServer(
    private val config: BridgeRuntimeConfig,
) {
    private var server: HttpServer? = null
    private val running = AtomicBoolean(false)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", config.listenPort), 0)
        http.executor = Executors.newCachedThreadPool()
        http.createContext("/") { exchange ->
            try {
                handle(exchange)
            } catch (t: Throwable) {
                writeJson(exchange, 502, JSONObject().put("error", t.message ?: "bridge error"))
            } finally {
                try {
                    exchange.close()
                } catch (_: Exception) {
                }
            }
        }
        http.start()
        server = http
    }

    fun stop() {
        running.set(false)
        server?.stop(0)
        server = null
    }

    fun isRunning(): Boolean = running.get() && server != null

    private fun handle(exchange: HttpExchange) {
        when (exchange.requestMethod.uppercase()) {
            "OPTIONS" -> handleOptions(exchange)
            "GET" -> handleGet(exchange)
            "POST" -> handlePost(exchange)
            else -> exchange.sendResponseHeaders(405, -1)
        }
    }

    private fun handleOptions(exchange: HttpExchange) {
        val h = exchange.responseHeaders
        h.add("Access-Control-Allow-Origin", "*")
        h.add("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        h.add("Access-Control-Allow-Headers", "*")
        exchange.sendResponseHeaders(200, -1)
    }

    private fun handleGet(exchange: HttpExchange) {
        val target = joinUpstream(exchange.requestURI.rawPath, exchange.requestURI.rawQuery)
        val conn = openConnection(target, "GET", exchange.requestHeaders, null)
        relayFullResponse(exchange, conn)
    }

    private fun handlePost(exchange: HttpExchange) {
        val bodyBytes = exchange.requestBody.readBytes()
        val bodyText = bodyBytes.toString(StandardCharsets.UTF_8)
        val reqJson = try {
            if (bodyText.isBlank()) JSONObject() else JSONObject(bodyText)
        } catch (_: Exception) {
            JSONObject()
        }

        val path = (exchange.requestURI.path ?: "").trimEnd('/')
        val model = reqJson.optString("model", "")
        val accept = exchange.requestHeaders.getFirst("Accept") ?: ""
        val clientWantsStream =
            accept.contains("text/event-stream", ignoreCase = true) || reqJson.optBoolean("stream", false)

        val isResponses = path.endsWith("/responses") || path.contains("/responses")
        val needConvert = isResponses && config.needsProtocolConversion(model)

        if (needConvert) {
            // 配置命中：responses → 上游 chat 流式 → 回 responses SSE
            handleResponsesViaChatStream(exchange, bodyText, reqJson, model, clientWantsStream)
        } else {
            // 未命中或非 responses：原样透传（仍清洗 tools 空 enum，避免 Gemini 400）
            val sanitized = sanitizeRequestBodyTools(bodyBytes)
            val target = joinUpstream(exchange.requestURI.rawPath, exchange.requestURI.rawQuery)
            val conn = openConnection(target, "POST", exchange.requestHeaders, sanitized)
            if ((conn.contentType ?: "").contains("text/event-stream", ignoreCase = true)) {
                relaySse(exchange, conn)
            } else {
                relayFullResponse(exchange, conn)
            }
        }
    }


    private fun handleResponsesViaChatStream(
        exchange: HttpExchange,
        rawBody: String,
        reqJson: JSONObject,
        model: String,
        clientWantsStream: Boolean,
    ) {
        if (model.isBlank()) {
            writeJson(exchange, 400, JSONObject().put("error", "missing model"))
            return
        }

        val messages = parsePromptToMessages(rawBody, reqJson)
        val upstreamPayload = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("stream", true)

        if (reqJson.has("temperature")) {
            try {
                upstreamPayload.put("temperature", reqJson.getDouble("temperature"))
            } catch (_: Exception) {
            }
        }
        if (reqJson.has("tools")) {
            upstreamPayload.put("tools", convertResponsesToolsToChat(reqJson.optJSONArray("tools") ?: JSONArray()))
        }
        if (reqJson.has("tool_choice")) {
            upstreamPayload.put("tool_choice", reqJson.get("tool_choice"))
        }

        val target = config.upstreamBaseUrl.trimEnd('/') + "/chat/completions"
        val headers = Headers()
        headers.add("Content-Type", "application/json")
        headers.add("Accept", "text/event-stream")
        headers.add("User-Agent", "AS-API-Bridge/1.1")
        resolveAuth(exchange.requestHeaders)?.let { headers.add("Authorization", it) }

        val conn = openConnection(
            target,
            "POST",
            headers,
            upstreamPayload.toString().toByteArray(StandardCharsets.UTF_8),
        )
        val code = conn.responseCode
        if (code !in 200..299) {
            val err = (conn.errorStream ?: conn.inputStream)?.readBytes() ?: ByteArray(0)
            writeRaw(exchange, code, "application/json", err)
            return
        }

        // 无论客户端是否声明 stream，/responses 统一回 SSE
        startSse(exchange)
        val os = exchange.responseBody
        try {
            pipeChatSseToResponsesSse(conn, os, model)
        } finally {
            try {
                os.flush()
                os.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun pipeChatSseToResponsesSse(conn: HttpURLConnection, os: OutputStream, model: String) {
        val responseId = "resp_${System.currentTimeMillis()}"
        val created = System.currentTimeMillis() / 1000
        var seq = 0
        fun nextSeq(): Int = seq++

        data class MsgItem(val id: String, val outputIndex: Int, val textParts: MutableList<String> = mutableListOf())
        data class FcItem(
            val id: String,
            val callId: String,
            val outputIndex: Int,
            var name: String = "",
            var arguments: String = "",
            var nameSent: Boolean = false,
        )

        val messageItems = mutableListOf<MsgItem>()
        val functionItems = linkedMapOf<Int, FcItem>() // tool index -> item
        var usage: JSONObject? = null
        var finishReason: String? = null

        fun baseResponse(status: String, output: JSONArray? = null, completedAt: Long? = null, usageObj: JSONObject? = null): JSONObject {
            val obj = JSONObject()
                .put("id", responseId)
                .put("object", "response")
                .put("created_at", created)
                .put("status", status)
                .put("model", model)
                .put("output", output ?: JSONArray())
                .put("error", JSONObject.NULL)
                .put("incomplete_details", JSONObject.NULL)
                .put("instructions", JSONObject.NULL)
                .put("max_output_tokens", JSONObject.NULL)
                .put("parallel_tool_calls", true)
                .put("previous_response_id", JSONObject.NULL)
                .put("reasoning", JSONObject().put("effort", JSONObject.NULL).put("summary", JSONObject.NULL))
                .put("store", true)
                .put("temperature", 1.0)
                .put("text", JSONObject().put("format", JSONObject().put("type", "text")))
                .put("tool_choice", "auto")
                .put("tools", JSONArray())
                .put("top_p", 1.0)
                .put("truncation", "disabled")
                .put("user", JSONObject.NULL)
                .put("metadata", JSONObject())
            if (completedAt != null) obj.put("completed_at", completedAt)
            if (usageObj != null) {
                val inTok = usageObj.optInt("prompt_tokens", usageObj.optInt("input_tokens", 0))
                val outTok = usageObj.optInt("completion_tokens", usageObj.optInt("output_tokens", 0))
                val total = usageObj.optInt("total_tokens", inTok + outTok)
                obj.put(
                    "usage",
                    JSONObject()
                        .put("input_tokens", inTok)
                        .put("output_tokens", outTok)
                        .put("total_tokens", total)
                        .put("input_tokens_details", JSONObject().put("cached_tokens", 0))
                        .put("output_tokens_details", JSONObject().put("reasoning_tokens", 0)),
                )
            } else {
                obj.put("usage", JSONObject.NULL)
            }
            return obj
        }

        fun ensureMessage(): MsgItem {
            if (messageItems.isNotEmpty()) return messageItems[0]
            val msgId = "msg_${System.currentTimeMillis()}"
            val outputIndex = messageItems.size + functionItems.size
            val item = MsgItem(msgId, outputIndex)
            messageItems += item
            writeSse(
                os, "response.output_item.added",
                JSONObject()
                    .put("type", "response.output_item.added")
                    .put("sequence_number", nextSeq())
                    .put("output_index", outputIndex)
                    .put(
                        "item",
                        JSONObject()
                            .put("id", msgId)
                            .put("type", "message")
                            .put("status", "in_progress")
                            .put("role", "assistant")
                            .put("content", JSONArray()),
                    ),
            )
            writeSse(
                os, "response.content_part.added",
                JSONObject()
                    .put("type", "response.content_part.added")
                    .put("sequence_number", nextSeq())
                    .put("output_index", outputIndex)
                    .put("content_index", 0)
                    .put("item_id", msgId)
                    .put(
                        "part",
                        JSONObject()
                            .put("type", "output_text")
                            .put("text", "")
                            .put("annotations", JSONArray())
                            .put("logprobs", JSONArray()),
                    ),
            )
            return item
        }

        fun ensureFunction(index: Int, toolId: String?, name: String?): FcItem {
            functionItems[index]?.let { existing ->
                if (!name.isNullOrBlank() && existing.name.isBlank()) {
                    existing.name = name
                    existing.nameSent = true
                }
                return existing
            }
            val callId = toolId ?: "call_${System.currentTimeMillis()}_$index"
            val itemId = "fc_${System.currentTimeMillis()}_$index"
            val outputIndex = messageItems.size + functionItems.size
            val item = FcItem(itemId, callId, outputIndex, name = name ?: "", nameSent = !name.isNullOrBlank())
            functionItems[index] = item
            writeSse(
                os, "response.output_item.added",
                JSONObject()
                    .put("type", "response.output_item.added")
                    .put("sequence_number", nextSeq())
                    .put("output_index", outputIndex)
                    .put(
                        "item",
                        JSONObject()
                            .put("id", itemId)
                            .put("type", "function_call")
                            .put("status", "in_progress")
                            .put("call_id", callId)
                            .put("name", item.name)
                            .put("arguments", ""),
                    ),
            )
            return item
        }

        writeSse(
            os, "response.created",
            JSONObject().put("type", "response.created").put("sequence_number", nextSeq()).put("response", baseResponse("in_progress")),
        )
        writeSse(
            os, "response.in_progress",
            JSONObject().put("type", "response.in_progress").put("sequence_number", nextSeq()).put("response", baseResponse("in_progress")),
        )

        val reader = BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8))
        reader.useLines { lines ->
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith(":")) continue
                if (!trimmed.startsWith("data:")) continue
                val data = trimmed.removePrefix("data:").trim()
                if (data == "[DONE]") break
                val chunk = try {
                    JSONObject(data)
                } catch (_: Exception) {
                    continue
                }
                if (chunk.optJSONObject("usage") != null) usage = chunk.getJSONObject("usage")
                val choices = chunk.optJSONArray("choices") ?: continue
                if (choices.length() == 0) continue
                val choice0 = choices.optJSONObject(0) ?: continue
                if (!choice0.isNull("finish_reason")) finishReason = choice0.optString("finish_reason")

                val delta = choice0.optJSONObject("delta") ?: JSONObject()

                // text
                var piece: Any? = if (delta.has("content") && !delta.isNull("content")) delta.get("content") else null
                if (piece == null && choice0.has("text") && !choice0.isNull("text")) piece = choice0.get("text")
                if (piece == null && choice0.optJSONObject("message") != null) {
                    val msgObj = choice0.getJSONObject("message")
                    if (!msgObj.isNull("content")) piece = msgObj.opt("content")
                }
                val textPiece = extractCleanText(piece)
                if (textPiece.isNotEmpty()) {
                    val mi = ensureMessage()
                    mi.textParts += textPiece
                    writeSse(
                        os, "response.output_text.delta",
                        JSONObject()
                            .put("type", "response.output_text.delta")
                            .put("sequence_number", nextSeq())
                            .put("output_index", mi.outputIndex)
                            .put("content_index", 0)
                            .put("item_id", mi.id)
                            .put("delta", textPiece)
                            .put("logprobs", JSONArray()),
                    )
                }

                // tool_calls
                var toolCalls = delta.optJSONArray("tool_calls")
                if (toolCalls == null && choice0.optJSONObject("message") != null) {
                    toolCalls = choice0.getJSONObject("message").optJSONArray("tool_calls")
                }
                if (toolCalls == null) toolCalls = choice0.optJSONArray("tool_calls")
                if (toolCalls != null) {
                    for (i in 0 until toolCalls.length()) {
                        val tc = toolCalls.optJSONObject(i) ?: continue
                        val idx = if (tc.has("index")) tc.optInt("index") else i
                        val fn = tc.optJSONObject("function") ?: JSONObject()
                        val name = fn.optString("name", tc.optString("name", null))
                        val argsPiece = when {
                            fn.has("arguments") -> fn.optString("arguments")
                            tc.has("arguments") -> tc.optString("arguments")
                            else -> null
                        }
                        val fc = ensureFunction(idx, tc.optString("id", null), name)
                        if (!argsPiece.isNullOrEmpty()) {
                            fc.arguments += argsPiece
                            writeSse(
                                os, "response.function_call_arguments.delta",
                                JSONObject()
                                    .put("type", "response.function_call_arguments.delta")
                                    .put("sequence_number", nextSeq())
                                    .put("output_index", fc.outputIndex)
                                    .put("item_id", fc.id)
                                    .put("delta", argsPiece),
                            )
                        }
                    }
                }

                // legacy function_call
                val functionCall = delta.optJSONObject("function_call")
                if (functionCall != null) {
                    val fc = ensureFunction(0, functionCall.optString("id", null), functionCall.optString("name", null))
                    val argsPiece = functionCall.optString("arguments", null)
                    if (!argsPiece.isNullOrEmpty()) {
                        fc.arguments += argsPiece
                        writeSse(
                            os, "response.function_call_arguments.delta",
                            JSONObject()
                                .put("type", "response.function_call_arguments.delta")
                                .put("sequence_number", nextSeq())
                                .put("output_index", fc.outputIndex)
                                .put("item_id", fc.id)
                                .put("delta", argsPiece),
                        )
                    }
                }
            }
        }

        val finalOutput = JSONArray()

        // close message items
        for (mi in messageItems) {
            val fullText = mi.textParts.joinToString("")
            val completed = JSONObject()
                .put("id", mi.id)
                .put("type", "message")
                .put("status", "completed")
                .put("role", "assistant")
                .put(
                    "content",
                    JSONArray().put(
                        JSONObject()
                            .put("type", "output_text")
                            .put("text", fullText)
                            .put("annotations", JSONArray())
                            .put("logprobs", JSONArray()),
                    ),
                )
            writeSse(
                os, "response.output_text.done",
                JSONObject()
                    .put("type", "response.output_text.done")
                    .put("sequence_number", nextSeq())
                    .put("output_index", mi.outputIndex)
                    .put("content_index", 0)
                    .put("item_id", mi.id)
                    .put("text", fullText)
                    .put("logprobs", JSONArray()),
            )
            writeSse(
                os, "response.content_part.done",
                JSONObject()
                    .put("type", "response.content_part.done")
                    .put("sequence_number", nextSeq())
                    .put("output_index", mi.outputIndex)
                    .put("content_index", 0)
                    .put("item_id", mi.id)
                    .put(
                        "part",
                        JSONObject()
                            .put("type", "output_text")
                            .put("text", fullText)
                            .put("annotations", JSONArray())
                            .put("logprobs", JSONArray()),
                    ),
            )
            writeSse(
                os, "response.output_item.done",
                JSONObject()
                    .put("type", "response.output_item.done")
                    .put("sequence_number", nextSeq())
                    .put("output_index", mi.outputIndex)
                    .put("item", completed),
            )
            finalOutput.put(completed)
        }

        // close function calls
        for ((_, fc) in functionItems) {
            writeSse(
                os, "response.function_call_arguments.done",
                JSONObject()
                    .put("type", "response.function_call_arguments.done")
                    .put("sequence_number", nextSeq())
                    .put("output_index", fc.outputIndex)
                    .put("item_id", fc.id)
                    .put("arguments", fc.arguments),
            )
            val completed = JSONObject()
                .put("id", fc.id)
                .put("type", "function_call")
                .put("status", "completed")
                .put("call_id", fc.callId)
                .put("name", fc.name)
                .put("arguments", fc.arguments)
            writeSse(
                os, "response.output_item.done",
                JSONObject()
                    .put("type", "response.output_item.done")
                    .put("sequence_number", nextSeq())
                    .put("output_index", fc.outputIndex)
                    .put("item", completed),
            )
            finalOutput.put(completed)
        }

        if (finalOutput.length() == 0) {
            val msgId = "msg_${System.currentTimeMillis()}"
            val empty = JSONObject()
                .put("id", msgId)
                .put("type", "message")
                .put("status", "completed")
                .put("role", "assistant")
                .put(
                    "content",
                    JSONArray().put(
                        JSONObject().put("type", "output_text").put("text", "").put("annotations", JSONArray()).put("logprobs", JSONArray()),
                    ),
                )
            writeSse(
                os, "response.output_item.added",
                JSONObject()
                    .put("type", "response.output_item.added")
                    .put("sequence_number", nextSeq())
                    .put("output_index", 0)
                    .put(
                        "item",
                        JSONObject().put("id", msgId).put("type", "message").put("status", "in_progress").put("role", "assistant").put("content", JSONArray()),
                    ),
            )
            writeSse(
                os, "response.output_item.done",
                JSONObject()
                    .put("type", "response.output_item.done")
                    .put("sequence_number", nextSeq())
                    .put("output_index", 0)
                    .put("item", empty),
            )
            finalOutput.put(empty)
        }

        writeSse(
            os, "response.completed",
            JSONObject()
                .put("type", "response.completed")
                .put("sequence_number", nextSeq())
                .put(
                    "response",
                    baseResponse(
                        "completed",
                        finalOutput,
                        System.currentTimeMillis() / 1000,
                        usage,
                    ),
                ),
        )
        os.write("\n".toByteArray(StandardCharsets.UTF_8))
        os.flush()
    }

    private fun joinUpstream(rawPath: String?, rawQuery: String?): String {
        var path = rawPath ?: "/"
        if (path.startsWith("/v1")) {
            path = path.removePrefix("/v1")
            if (path.isEmpty()) path = "/"
        }
        val base = config.upstreamBaseUrl.trimEnd('/')
        val url = base + path
        return if (!rawQuery.isNullOrBlank()) "$url?$rawQuery" else url
    }

    private fun resolveAuth(incoming: Headers): String? {
        val auth = incoming.getFirst("Authorization")?.trim()
        if (!auth.isNullOrBlank()) return auth
        val xApiKey = incoming.entries.firstOrNull { it.key.equals("x-api-key", true) }?.value?.firstOrNull()?.trim()
        if (!xApiKey.isNullOrBlank()) {
            return if (xApiKey.startsWith("Bearer ", true)) xApiKey else "Bearer $xApiKey"
        }
        val fallback = config.apiKey.trim()
        if (fallback.isNotBlank()) {
            return if (fallback.startsWith("Bearer ", true)) fallback else "Bearer $fallback"
        }
        return null
    }

    private fun openConnection(
        target: String,
        method: String,
        incoming: Headers,
        body: ByteArray?,
    ): HttpURLConnection {
        val conn = URL(target).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 15_000
        conn.readTimeout = 300_000
        conn.doInput = true
        conn.instanceFollowRedirects = true

        for ((key, values) in incoming) {
            val lower = key.lowercase()
            if (lower == "host" || lower == "content-length" || lower == "authorization") continue
            for (v in values) conn.addRequestProperty(key, v)
        }
        resolveAuth(incoming)?.let { conn.setRequestProperty("Authorization", it) }

        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Length", body.size.toString())
            if (conn.getRequestProperty("Content-Type").isNullOrBlank()) {
                conn.setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body) }
        }
        return conn
    }

    private fun relayFullResponse(exchange: HttpExchange, conn: HttpURLConnection) {
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.readBytes() ?: ByteArray(0)
        val rh = exchange.responseHeaders
        conn.headerFields?.forEach { (k, values) ->
            if (k == null) return@forEach
            val lower = k.lowercase()
            if (lower == "transfer-encoding" || lower == "content-length" || lower == "connection") return@forEach
            values?.forEach { rh.add(k, it) }
        }
        rh.add("Access-Control-Allow-Origin", "*")
        rh.set("Content-Length", body.size.toString())
        exchange.sendResponseHeaders(code, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun relaySse(exchange: HttpExchange, conn: HttpURLConnection) {
        val code = conn.responseCode
        val rh = exchange.responseHeaders
        conn.headerFields?.forEach { (k, values) ->
            if (k == null) return@forEach
            val lower = k.lowercase()
            if (lower == "transfer-encoding" || lower == "content-length" || lower == "connection") return@forEach
            values?.forEach { rh.add(k, it) }
        }
        if (rh.getFirst("Content-Type").isNullOrBlank()) {
            rh.set("Content-Type", "text/event-stream; charset=utf-8")
        }
        rh.set("Cache-Control", "no-cache, no-transform")
        rh.set("X-Accel-Buffering", "no")
        rh.set("Connection", "close")
        rh.add("Access-Control-Allow-Origin", "*")
        exchange.sendResponseHeaders(code, 0)
        val input = (if (code in 200..299) conn.inputStream else conn.errorStream) ?: return
        val buffered = BufferedInputStream(input)
        val os = exchange.responseBody
        val buf = ByteArray(256)
        try {
            while (true) {
                val n = buffered.read(buf)
                if (n < 0) break
                os.write(buf, 0, n)
                os.flush()
            }
        } finally {
            try {
                os.close()
            } catch (_: Exception) {
            }
            try {
                buffered.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun startSse(exchange: HttpExchange) {
        val h = exchange.responseHeaders
        h.set("Content-Type", "text/event-stream; charset=utf-8")
        h.set("Cache-Control", "no-cache, no-transform")
        h.set("Connection", "close")
        h.set("X-Accel-Buffering", "no")
        h.add("Access-Control-Allow-Origin", "*")
        exchange.sendResponseHeaders(200, 0)
    }

    private fun writeSse(os: OutputStream, event: String?, data: Any) {
        if (!event.isNullOrBlank()) {
            os.write("event: $event\n".toByteArray(StandardCharsets.UTF_8))
        }
        val payload = when (data) {
            is JSONObject, is JSONArray -> data.toString()
            else -> data.toString()
        }
        os.write("data: $payload\n\n".toByteArray(StandardCharsets.UTF_8))
        os.flush()
    }

    private fun sanitizeJsonSchema(node: Any?): Any? {
        when (node) {
            is JSONArray -> {
                val arr = JSONArray()
                for (i in 0 until node.length()) arr.put(sanitizeJsonSchema(node.get(i)))
                return arr
            }
            is JSONObject -> {
                val out = JSONObject()
                for (key in node.keys()) {
                    out.put(key, sanitizeJsonSchema(node.get(key)))
                }
                if (out.opt("enum") is JSONArray) {
                    val cleaned = JSONArray()
                    val enumArr = out.getJSONArray("enum")
                    for (i in 0 until enumArr.length()) {
                        val item = enumArr.get(i)
                        if (item == null || item == JSONObject.NULL) continue
                        if (item is String && item.trim().isEmpty()) continue
                        cleaned.put(item)
                    }
                    if (cleaned.length() > 0) out.put("enum", cleaned) else out.remove("enum")
                }
                for (key in listOf("anyOf", "oneOf", "allOf")) {
                    if (out.opt(key) is JSONArray && out.getJSONArray(key).length() == 0) out.remove(key)
                }
                if (out.opt("required") is JSONArray) {
                    val req = JSONArray()
                    val raw = out.getJSONArray("required")
                    for (i in 0 until raw.length()) {
                        val r = raw.optString(i, null) ?: continue
                        if (r.isNotBlank()) req.put(r)
                    }
                    if (req.length() > 0) out.put("required", req) else out.remove("required")
                }
                if (out.has("properties") && (out.isNull("properties") || out.get("properties") == JSONObject.NULL)) {
                    out.put("properties", JSONObject())
                }
                return out
            }
            else -> return node
        }
    }

    private fun convertResponsesToolsToChat(tools: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until tools.length()) {
            val t = tools.optJSONObject(i) ?: continue
            if (t.optString("type") == "function" && t.optJSONObject("function") != null) {
                val fn = JSONObject(t.getJSONObject("function").toString())
                val params = sanitizeJsonSchema(fn.opt("parameters") ?: JSONObject().put("type", "object").put("properties", JSONObject()))
                fn.put("name", fn.optString("name", t.optString("name", "tool")))
                fn.put("description", fn.optString("description", ""))
                fn.put("parameters", params as? JSONObject ?: JSONObject().put("type", "object").put("properties", JSONObject()))
                out.put(JSONObject().put("type", "function").put("function", fn))
                continue
            }
            if (t.optString("type") == "function" || (t.has("name") && (t.has("parameters") || t.has("description")))) {
                val params = sanitizeJsonSchema(t.opt("parameters") ?: JSONObject().put("type", "object").put("properties", JSONObject()))
                out.put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", t.optString("name", "tool"))
                                .put("description", t.optString("description", ""))
                                .put("parameters", params as? JSONObject ?: JSONObject().put("type", "object").put("properties", JSONObject())),
                        ),
                )
                continue
            }
            out.put(sanitizeJsonSchema(t))
        }
        return out
    }

    private fun sanitizeRequestBodyTools(body: ByteArray): ByteArray {
        if (body.isEmpty()) return body
        return try {
            val obj = JSONObject(body.toString(StandardCharsets.UTF_8))
            if (!obj.has("tools") || obj.optJSONArray("tools") == null) return body
            obj.put("tools", convertResponsesToolsToChat(obj.getJSONArray("tools")))
            obj.toString().toByteArray(StandardCharsets.UTF_8)
        } catch (_: Exception) {
            body
        }
    }

    private fun contentToText(content: Any?): String {
        return when (content) {
            null -> ""
            is String -> content
            is JSONArray -> {
                val parts = mutableListOf<String>()
                for (i in 0 until content.length()) {
                    val part = content.opt(i)
                    if (part is JSONObject) {
                        parts += part.optString("text", part.optString("content", ""))
                    } else {
                        parts += part?.toString().orEmpty()
                    }
                }
                parts.filter { it.isNotBlank() }.joinToString("\n")
            }
            is JSONObject -> content.optString("text", content.optString("content", content.toString()))
            else -> content.toString()
        }
    }

    private fun extractCleanText(replyRaw: Any?): String {
        if (replyRaw == null || replyRaw == JSONObject.NULL) return ""
        val replyStr = replyRaw.toString().trim()
        if (replyStr == "null") return ""
        if (replyStr.startsWith("[") && replyStr.endsWith("]")) {
            try {
                val arr = JSONArray(replyStr)
                val texts = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    if (item.has("text")) texts += item.optString("text")
                }
                if (texts.isNotEmpty()) return texts.joinToString("\n")
            } catch (_: Exception) {
            }
        }
        if (replyRaw is JSONArray) {
            val texts = mutableListOf<String>()
            for (i in 0 until replyRaw.length()) {
                val item = replyRaw.optJSONObject(i) ?: continue
                if (item.has("text")) texts += item.optString("text")
            }
            if (texts.isNotEmpty()) return texts.joinToString("\n")
        }
        return replyStr
    }

    private fun parsePromptToMessages(rawData: String, reqJson: JSONObject): JSONArray {
        val messages = JSONArray()
        val prompt = when {
            reqJson.has("prompt") -> reqJson.get("prompt")
            reqJson.has("input") -> reqJson.get("input")
            else -> null
        }

        fun add(role: String, content: Any?, extra: JSONObject? = null) {
            val m = JSONObject().put("role", role)
            if (content == null) m.put("content", JSONObject.NULL) else m.put("content", content)
            extra?.keys()?.forEach { k -> m.put(k, extra.get(k)) }
            messages.put(m)
        }

        when (prompt) {
            is String -> if (prompt.isNotBlank()) add("user", prompt.replace("\r\n", "\n").trim())
            is JSONArray -> {
                val pendingToolCalls = JSONArray()
                fun flushToolCalls() {
                    if (pendingToolCalls.length() == 0) return
                    val m = JSONObject()
                        .put("role", "assistant")
                        .put("content", JSONObject.NULL)
                        .put("tool_calls", JSONArray(pendingToolCalls.toString()))
                    messages.put(m)
                    while (pendingToolCalls.length() > 0) pendingToolCalls.remove(0)
                }
                for (i in 0 until prompt.length()) {
                    when (val item = prompt.get(i)) {
                        is String -> {
                            flushToolCalls()
                            add("user", item)
                        }
                        is JSONObject -> {
                            when (item.optString("type")) {
                                "function_call" -> {
                                    val callId = item.optString("call_id", item.optString("id", "call_$i"))
                                    pendingToolCalls.put(
                                        JSONObject()
                                            .put("id", callId)
                                            .put("type", "function")
                                            .put(
                                                "function",
                                                JSONObject()
                                                    .put("name", item.optString("name", ""))
                                                    .put("arguments", item.optString("arguments", "")),
                                            ),
                                    )
                                }
                                "function_call_output" -> {
                                    flushToolCalls()
                                    val m = JSONObject()
                                        .put("role", "tool")
                                        .put("tool_call_id", item.optString("call_id", item.optString("id", "")))
                                        .put(
                                            "content",
                                            if (item.has("output")) item.get("output").toString() else item.toString(),
                                        )
                                    messages.put(m)
                                }
                                "reasoning" -> {
                                    // skip
                                }
                                else -> {
                                    flushToolCalls()
                                    val role = item.optString("role", "user")
                                    val content = if (item.has("content")) item.get("content") else item.opt("text")
                                    add(role, contentToText(content).ifBlank { item.toString() })
                                }
                            }
                        }
                    }
                }
                flushToolCalls()
            }
            else -> {
                if (reqJson.optJSONArray("messages") != null) {
                    val arr = reqJson.getJSONArray("messages")
                    for (i in 0 until arr.length()) {
                        when (val msg = arr.get(i)) {
                            is String -> add("user", msg)
                            is JSONObject -> {
                                val role = msg.optString("role", "user")
                                val content = if (msg.has("content")) msg.get("content") else msg.opt("text")
                                add(role, contentToText(content))
                            }
                        }
                    }
                } else {
                    add("user", rawData)
                }
            }
        }
        if (messages.length() == 0) add("user", "Hello")
        return messages
    }

    private fun writeJson(exchange: HttpExchange, code: Int, obj: JSONObject) {
        writeRaw(exchange, code, "application/json; charset=utf-8", obj.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeRaw(exchange: HttpExchange, code: Int, contentType: String, body: ByteArray) {
        val h = exchange.responseHeaders
        h.set("Content-Type", contentType)
        h.add("Access-Control-Allow-Origin", "*")
        h.set("Content-Length", body.size.toString())
        exchange.sendResponseHeaders(code, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
}
