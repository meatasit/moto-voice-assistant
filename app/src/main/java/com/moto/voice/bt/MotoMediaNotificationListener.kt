package com.moto.voice.bt

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * v1.3.11 §1.1 — NotificationListenerService, originally presence-only.
 *
 * Android requires a bound [NotificationListenerService] before an app can call
 * [android.media.session.MediaSessionManager.getActiveSessions] to enumerate other
 * apps' MediaControllers. The manifest entry + user granting "Notification access" in
 * Settings is what unlocks the media-session API.
 *
 * The rider-facing rationale (surfaced in [com.moto.voice.SystemStatusActivity]
 * and [com.moto.voice.OnboardingActivity] as spec-required Thai copy):
 *   "อนุญาตให้ Moto Voice อ่านสถานะเพลง/วิดีโอ และควบคุมการเล่น (เล่น/หยุด/เลื่อน)".
 *
 * Optional — every code path that consults [com.moto.voice.media.MediaSessions]
 * falls back to media-key dispatch when the permission is denied so no feature
 * breaks; the rider just loses the "เล่นแล้วค่ะ" confirmation and precise seek.
 *
 * v1.4.14 — two uses of the notifications themselves, both for named target packages only:
 *  * [dismissMediaNotifications]: "ปิดแอป" dismisses the target's MEDIA notification, the same
 *    swipe a rider does to close a background player (see [com.moto.voice.media.CloseApps]).
 *    Only media notifications, only of the package the rider named; nothing else is touched.
 *  * [describeForDebug]: what YouTube is showing in the shade when a launch resolves, for the
 *    TV-companion question (see [com.moto.voice.debug.DebugEntry.mediaTvHint]). Read only.
 */
class MotoMediaNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun notificationsOf(pkg: String): List<StatusBarNotification>? =
        runCatching { activeNotifications?.filter { it.packageName == pkg }.orEmpty() }
            .onFailure { Log.w(TAG, "activeNotifications failed", it) }
            .getOrNull()

    companion object {
        private const val TAG = "MotoMediaNotifListener"

        /** The bound listener, or null when the system has not (re)bound it yet. */
        @Volatile private var instance: MotoMediaNotificationListener? = null

        /**
         * Ask the system to dismiss every media notification [pkg] has posted. Returns how
         * many media notifications were found and asked to go, or null when the listener is
         * not bound (then a rebind is requested so the next attempt can work). The system
         * ignores a cancel it will not honour, so the caller re-counts afterwards with
         * [mediaNotificationCount] rather than trusting this number.
         */
        fun dismissMediaNotifications(context: Context, pkg: String): Int? {
            val svc = instance ?: run {
                requestRebindQuietly(context)
                return null
            }
            val media = svc.notificationsOf(pkg)
                ?.filter { isMedia(it.notification) } ?: return null
            media.forEach { sbn -> runCatching { svc.cancelNotification(sbn.key) } }
            return media.size
        }

        /** Media notifications [pkg] still has, or null when the listener is not bound. */
        fun mediaNotificationCount(pkg: String): Int? =
            instance?.notificationsOf(pkg)?.count { isMedia(it.notification) }

        /**
         * Short read-only description of every notification [pkg] has in the shade, for the
         * debug log: "unbound", "0", or "<channel>:<title>|…" with a media marker. See
         * [MediaNotificationRules.describe].
         */
        fun describeForDebug(pkg: String): String {
            val list = instance?.notificationsOf(pkg) ?: return "unbound"
            return MediaNotificationRules.describe(
                list.map { sbn ->
                    val n = sbn.notification
                    MediaNotificationRules.Item(
                        channel = n.channelId,
                        title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                        media = isMedia(n),
                    )
                }
            )
        }

        private fun isMedia(n: Notification?): Boolean = n != null && MediaNotificationRules.isMedia(
            hasMediaSession = n.extras?.containsKey(Notification.EXTRA_MEDIA_SESSION) == true,
            category = n.category,
        )

        private fun requestRebindQuietly(context: Context) {
            runCatching {
                NotificationListenerService.requestRebind(
                    ComponentName(context, MotoMediaNotificationListener::class.java)
                )
            }.onFailure { Log.w(TAG, "requestRebind failed", it) }
        }
    }
}

/** v1.4.14 — the pure rules behind [MotoMediaNotificationListener], testable on the JVM. */
object MediaNotificationRules {

    data class Item(val channel: String?, val title: String?, val media: Boolean)

    private const val TITLE_MAX = 40
    private const val TOTAL_MAX = 240

    /** [Notification.CATEGORY_TRANSPORT], spelled out so the JVM tests need no android.jar value. */
    private const val CATEGORY_TRANSPORT = "transport"

    /** A media-player notification: it carries a session token or is filed as transport. */
    fun isMedia(hasMediaSession: Boolean, category: String?): Boolean =
        hasMediaSession || category == CATEGORY_TRANSPORT

    /** "0" for none, else items joined by "|", each "[media]<channel>:<title>", capped. */
    fun describe(items: List<Item>): String {
        if (items.isEmpty()) return "0"
        val text = items.joinToString("|") { item ->
            val title = item.title?.replace(Regex("\\s+"), " ")?.trim()?.take(TITLE_MAX).orEmpty()
            (if (item.media) "media " else "") + "${item.channel ?: "?"}:$title"
        }
        return if (text.length <= TOTAL_MAX) text else text.take(TOTAL_MAX) + "…"
    }
}
