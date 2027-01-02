package com.pixel.lockdock

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat

/**
 * 只用來判斷「鎖定畫面現在有沒有通知」：Pixel 有通知時大時鐘會縮小，
 * 時鐘右邊的行程就要先收起來，改放回月曆右邊。不讀通知內容、不存任何東西。
 */
class LockNotificationListener : NotificationListenerService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val recomputeRunnable = Runnable { recompute() }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        scheduleRecompute(0L)
    }

    override fun onListenerDisconnected() {
        connected = false
        mainHandler.removeCallbacks(recomputeRunnable)
        updateState(false)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        scheduleRecompute(120L)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?, rankingMap: RankingMap?) {
        scheduleRecompute(120L)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        scheduleRecompute(120L)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?, rankingMap: RankingMap?) {
        scheduleRecompute(120L)
    }

    override fun onNotificationRankingUpdate(rankingMap: RankingMap?) {
        scheduleRecompute(200L)
    }

    private fun scheduleRecompute(delayMs: Long) {
        mainHandler.removeCallbacks(recomputeRunnable)
        mainHandler.postDelayed(recomputeRunnable, delayMs)
    }

    private fun recompute() {
        if (!connected) return
        // 系統設定「鎖定畫面不顯示通知」→ 時鐘永遠不會縮小
        val showOnLock = readSecureInt("lock_screen_show_notifications", 1) != 0
        if (!showOnLock) {
            updateState(false)
            return
        }
        // 「顯示靜音通知」讀不到就當作不顯示（Pixel 預設）
        val showSilent = readSecureInt("lock_screen_show_silent_notifications", 0) != 0

        val active = runCatching { activeNotifications }.getOrNull() ?: emptyArray()
        val rankingMap = runCatching { currentRanking }.getOrNull()
        val ranking = Ranking()
        var visible = false
        for (sbn in active) {
            if (sbn.packageName == packageName) continue
            val n = sbn.notification ?: continue
            if (n.visibility == Notification.VISIBILITY_SECRET) continue

            val hasRanking = rankingMap?.getRanking(sbn.key, ranking) == true
            val importance = if (hasRanking) ranking.importance else NotificationManager.IMPORTANCE_DEFAULT
            if (hasRanking) {
                if (ranking.isSuspended) continue
                if (ranking.lockscreenVisibilityOverride == Notification.VISIBILITY_SECRET) continue
            }

            // 播放中的音樂（鎖定畫面的媒體播放器）也會讓時鐘縮小
            val isMedia = n.extras?.containsKey(Notification.EXTRA_MEDIA_SESSION) == true
            if (isMedia) {
                visible = true
                break
            }
            if (importance <= NotificationManager.IMPORTANCE_MIN) continue
            if (importance == NotificationManager.IMPORTANCE_LOW && !showSilent) continue
            visible = true
            break
        }
        updateState(visible)
    }

    private fun readSecureInt(key: String, def: Int): Int =
        runCatching { Settings.Secure.getInt(contentResolver, key, def) }.getOrDefault(def)

    private fun updateState(visible: Boolean) {
        if (hasLockScreenNotifications == visible) return
        hasLockScreenNotifications = visible
        LockScreenOverlayService.onLockScreenNotificationsChanged()
    }

    companion object {
        @Volatile
        var connected: Boolean = false
            private set

        /** 鎖定畫面上現在有會讓時鐘縮小的通知 */
        @Volatile
        var hasLockScreenNotifications: Boolean = false
            private set

        fun isAccessGranted(context: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

        fun settingsIntent(context: Context): Intent =
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
                putExtra(
                    Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    ComponentName(context, LockNotificationListener::class.java).flattenToString()
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
    }
}
