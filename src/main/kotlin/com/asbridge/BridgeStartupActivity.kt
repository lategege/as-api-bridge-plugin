package com.asbridge

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

class BridgeStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val state = BridgeSettingsState.getInstance()
        if (state.autoStart && !BridgeServerManager.isRunning()) {
            try {
                BridgeServerManager.start(state)
                BridgeNotifications.info(
                    "AS API Bridge auto-started on http://127.0.0.1:${state.listenPort}/v1",
                    project
                )
            } catch (t: Throwable) {
                BridgeNotifications.error("Auto-start failed: ${t.message}", project)
            }
        }
    }
}
