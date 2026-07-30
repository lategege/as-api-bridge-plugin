package com.asbridge

import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel

class BridgeSettingsPanel {
    private val portField = JBTextField()
    private val apiKeyField = JBPasswordField().apply {
        emptyText.text = "可选；优先透传客户端 Authorization"
    }
    private val upstreamField = JBTextField().apply {
        emptyText.text = "例如 http://127.0.0.1:3000/v1（必填）"
    }
    private val autoStartCheck = JBCheckBox("IDE 启动时自动启动 Bridge")
    private val convertModelsArea = JBTextArea(8, 40).apply {
        lineWrap = false
        emptyText.text = "gemini*  或  *  或  精确模型名"
    }
    private val statusLabel = JBLabel("Status: stopped")

    val panel: JPanel = FormBuilder.createFormBuilder()
        .addLabeledComponent(JBLabel("Listen Port:"), portField, 1, false)
        .addLabeledComponent(JBLabel("API Key（可选，可留空）:"), apiKeyField, 1, false)
        .addLabeledComponent(JBLabel("Upstream Base URL（必填）:"), upstreamField, 1, false)
        .addComponent(autoStartCheck, 1)
        .addLabeledComponent(
            JBLabel("需要转换的模型:"),
            JBScrollPane(convertModelsArea).apply { preferredSize = Dimension(480, 140) },
            1,
            true,
        )
        .addComponent(JBLabel("命中列表：/v1/responses → 上游 chat 流式 → 回 responses SSE。未命中：原样透传。"), 1)
        .addComponent(JBLabel("支持精确名 / 前缀通配 gemini* / 全部 *。不改模型名称。"), 1)
        .addComponent(JBLabel("优先透传客户端 Authorization；Fallback API Key 仅在客户端未传时使用。"), 1)
        .addComponent(statusLabel, 1)
        .addComponentFillVertically(JPanel(), 0)
        .panel

    fun preferredFocusedComponent(): JComponent = portField

    fun loadFrom(state: BridgeSettingsState) {
        portField.text = state.listenPort.toString()
        apiKeyField.text = state.apiKey
        upstreamField.text = state.upstreamBaseUrl
        autoStartCheck.isSelected = state.autoStart
        convertModelsArea.text = state.convertModelsText
        refreshStatus()
    }

    fun applyTo(state: BridgeSettingsState) {
        val port = portField.text.trim().toIntOrNull()
            ?: throw IllegalArgumentException("Port must be an integer")
        if (port !in 1..65535) {
            throw IllegalArgumentException("Port must be between 1 and 65535")
        }
        val upstream = upstreamField.text.trim().trimEnd('/')
        if (upstream.isBlank()) {
            throw IllegalArgumentException("请填写 Upstream Base URL")
        }
        state.listenPort = port
        state.apiKey = String(apiKeyField.password)
        state.upstreamBaseUrl = upstream
        state.autoStart = autoStartCheck.isSelected
        state.convertModelsText = convertModelsArea.text
    }

    fun isModified(state: BridgeSettingsState): Boolean {
        val port = portField.text.trim().toIntOrNull()
        return port != state.listenPort ||
            String(apiKeyField.password) != state.apiKey ||
            upstreamField.text.trim().trimEnd('/') != state.upstreamBaseUrl ||
            autoStartCheck.isSelected != state.autoStart ||
            convertModelsArea.text != state.convertModelsText
    }

    fun refreshStatus() {
        val running = BridgeServerManager.isRunning()
        val port = BridgeServerManager.currentPort()
        statusLabel.text = if (running) {
            "Status: running on http://127.0.0.1:$port/v1"
        } else {
            "Status: stopped"
        }
    }
}
