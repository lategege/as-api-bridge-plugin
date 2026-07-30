package com.asbridge

import com.intellij.openapi.options.Configurable
import javax.swing.JComponent

class BridgeConfigurable : Configurable {
    private var panel: BridgeSettingsPanel? = null

    override fun getDisplayName(): String = "AS API Bridge"

    override fun createComponent(): JComponent {
        panel = BridgeSettingsPanel()
        return panel!!.panel
    }

    override fun isModified(): Boolean {
        val p = panel ?: return false
        return p.isModified(BridgeSettingsState.getInstance())
    }

    override fun apply() {
        val p = panel ?: return
        val state = BridgeSettingsState.getInstance()
        p.applyTo(state)
        // 配置变更后若服务在跑，提示重启
        if (BridgeServerManager.isRunning()) {
            BridgeServerManager.restart(state)
            BridgeNotifications.info("Bridge restarted with new settings on port ${state.listenPort}")
        }
        p.refreshStatus()
    }

    override fun reset() {
        panel?.loadFrom(BridgeSettingsState.getInstance())
        panel?.refreshStatus()
    }

    override fun disposeUIResources() {
        panel = null
    }
}
