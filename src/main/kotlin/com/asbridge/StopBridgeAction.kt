package com.asbridge

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent

class StopBridgeAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        BridgeServerManager.stop()
        BridgeNotifications.info("Bridge stopped", e.project)
    }
}
