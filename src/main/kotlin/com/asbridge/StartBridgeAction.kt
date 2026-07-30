package com.asbridge

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager

class StartBridgeAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                if (BridgeServerManager.isRunning()) {
                    ApplicationManager.getApplication().invokeLater {
                        BridgeNotifications.warn(
                            "Bridge already running on port ${BridgeServerManager.currentPort()}",
                            e.project
                        )
                    }
                    return@executeOnPooledThread
                }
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
