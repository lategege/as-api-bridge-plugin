package com.asbridge

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager

class ToggleBridgeAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        if (BridgeServerManager.isRunning()) {
            BridgeServerManager.stop()
            BridgeNotifications.info("Bridge stopped", e.project)
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val state = BridgeSettingsState.getInstance()
                BridgeServerManager.start(state)
                ApplicationManager.getApplication().invokeLater {
                    BridgeNotifications.info(
                        "Bridge started: http://127.0.0.1:${state.listenPort}/v1",
                        e.project
                    )
                }
            } catch (t: Throwable) {
                ApplicationManager.getApplication().invokeLater {
                    BridgeNotifications.error("Start failed: ${t.message}", e.project)
                }
            }
        }
    }
}
