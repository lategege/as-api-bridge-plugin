package com.asbridge

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import java.util.concurrent.atomic.AtomicReference

object BridgeServerManager {
    private val log = Logger.getInstance(BridgeServerManager::class.java)
    private val serverRef = AtomicReference<BridgeHttpServer?>(null)
    private val portRef = AtomicReference(0)

    @Synchronized
    fun start(state: BridgeSettingsState = BridgeSettingsState.getInstance()): Boolean {
        stop()
        return try {
            if (state.resolvedUpstream().isBlank()) {
                throw IllegalStateException("请先在 Settings → Tools → AS API Bridge 填写 Upstream Base URL")
            }
            val server = BridgeHttpServer(state.snapshot())
            server.start()
            serverRef.set(server)
            portRef.set(state.listenPort)
            log.info("AS API Bridge started on 127.0.0.1:${state.listenPort}")
            true
        } catch (t: Throwable) {
            log.warn("Failed to start AS API Bridge", t)
            serverRef.set(null)
            portRef.set(0)
            throw t
        }
    }

    @Synchronized
    fun stop() {
        serverRef.getAndSet(null)?.let {
            try {
                it.stop()
            } catch (t: Throwable) {
                log.warn("Error stopping bridge", t)
            }
        }
        portRef.set(0)
    }

    @Synchronized
    fun restart(state: BridgeSettingsState = BridgeSettingsState.getInstance()): Boolean {
        stop()
        return start(state)
    }

    fun isRunning(): Boolean = serverRef.get()?.isRunning() == true

    fun currentPort(): Int = portRef.get()

    fun startOnEdtSafe(state: BridgeSettingsState = BridgeSettingsState.getInstance()) {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                start(state)
                ApplicationManager.getApplication().invokeLater {
                    BridgeNotifications.info("AS API Bridge started on http://127.0.0.1:${state.listenPort}/v1")
                }
            } catch (t: Throwable) {
                ApplicationManager.getApplication().invokeLater {
                    BridgeNotifications.error("Failed to start Bridge: ${t.message}")
                }
            }
        }
    }
}

/** 启动时拷贝配置，避免运行中半更新 */
data class BridgeRuntimeConfig(
    val listenPort: Int,
    val apiKey: String,
    val upstreamBaseUrl: String,
    val convertModelPatterns: List<String>,
) {
    fun needsProtocolConversion(model: String): Boolean {
        val raw = model.trim()
        if (convertModelPatterns.isEmpty()) return false
        for (p in convertModelPatterns) {
            when {
                p == "*" -> return true
                p.endsWith("*") && raw.startsWith(p.removeSuffix("*"), ignoreCase = true) -> return true
                p.equals(raw, ignoreCase = true) -> return true
            }
        }
        return false
    }
}

fun BridgeSettingsState.snapshot(): BridgeRuntimeConfig = BridgeRuntimeConfig(
    listenPort = listenPort,
    apiKey = apiKey,
    upstreamBaseUrl = resolvedUpstream(),
    convertModelPatterns = parseConvertModelPatterns(),
)
