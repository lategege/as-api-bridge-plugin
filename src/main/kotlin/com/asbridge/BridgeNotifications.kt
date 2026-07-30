package com.asbridge

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.Project

object BridgeNotifications {
    private const val GROUP_ID = "AS API Bridge"

    fun info(message: String, project: Project? = null) {
        notify(message, NotificationType.INFORMATION, project)
    }

    fun warn(message: String, project: Project? = null) {
        notify(message, NotificationType.WARNING, project)
    }

    fun error(message: String, project: Project? = null) {
        notify(message, NotificationType.ERROR, project)
    }

    private fun notify(message: String, type: NotificationType, project: Project?) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup(GROUP_ID)
            .createNotification(message, type)
            .notify(project)
    }
}
