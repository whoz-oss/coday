package io.whozoss.agentos.notification.admin

/**
 * Persistence of the instance settings of notifications. Rows of ids that are no longer registered (a plugin was
 * removed) are kept and ignored, like the dormant choices of users.
 */
interface NotificationSettingRepository {
    fun findChannelSettings(): List<NotificationChannelSetting>

    fun findTypeSettings(): List<NotificationTypeSetting>

    fun saveChannelSetting(setting: NotificationChannelSetting)

    fun saveTypeSetting(setting: NotificationTypeSetting)
}
