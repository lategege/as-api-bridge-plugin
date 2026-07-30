package com.asbridge

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.XmlSerializerUtil

@Service(Service.Level.APP)
@State(name = "ASAPIBridgeSettings", storages = [Storage("as-api-bridge.xml")])
class BridgeSettingsState : PersistentStateComponent<BridgeSettingsState> {
    /** 本地监听端口 */
    var listenPort: Int = 8088

    /**
     * 可选兜底 API Key。
     * 优先透传 Android Studio 请求头 Authorization / x-api-key；
     * 仅当客户端未带鉴权时才使用。
     */
    var apiKey: String = ""  // 默认留空，由用户填写（也可只靠客户端透传）

    /** 上游 NewAPI Base，默认留空，由用户填写，例如 http://host:3000/v1 */
    var upstreamBaseUrl: String = ""

    /** IDE 启动时自动启动 Bridge */
    var autoStart: Boolean = false

    /**
     * 需要做协议转换的模型列表（不是改模型名）。
     * 命中后：/v1/responses → 上游 /chat/completions 流式 → 再转 responses SSE。
     * 未命中：原样透传请求/响应。
     *
     * 每行一个，支持：
     * - 精确：gemini-3.6-flash
     * - 前缀通配：gemini*
     * - 全部：*
     */
    var convertModelsText: String = """
        # 需要 responses→chat 流式转换的模型（每行一个）
        # 不在列表中的模型将原样透传
        gemini*
    """.trimIndent()

    override fun getState(): BridgeSettingsState = this

    override fun loadState(state: BridgeSettingsState) {
        XmlSerializerUtil.copyBean(state, this)
    }

    fun resolvedUpstream(): String = upstreamBaseUrl.trim().trimEnd('/')

    fun parseConvertModelPatterns(): List<String> {
        return convertModelsText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
    }

    /** 该 model 是否需要 responses→chat 协议转换 */
    fun needsProtocolConversion(model: String): Boolean {
        val raw = model.trim()
        val patterns = parseConvertModelPatterns()
        if (patterns.isEmpty()) return false
        for (p in patterns) {
            when {
                p == "*" -> return true
                p.endsWith("*") && raw.startsWith(p.removeSuffix("*")) -> return true
                p.equals(raw, ignoreCase = true) -> return true
            }
        }
        return false
    }

    companion object {
        fun getInstance(): BridgeSettingsState =
            ApplicationManager.getApplication().getService(BridgeSettingsState::class.java)
    }
}
