package id.osee.smartcsime.reader

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import id.osee.smartcsime.data.AuthPrefs

/**
 * Fallback automatic customer-chat reader via Android NotificationListenerService.
 * Captures incoming messages from whitelisted messaging apps into RAM-only ChatContextStore
 * even when AccessibilityService is not yet enabled.
 */
class ChatNotificationListenerService : NotificationListenerService() {
    companion object {
        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ).orEmpty()
            val target = ComponentName(context, ChatNotificationListenerService::class.java)
            return enabled.split(':').any { entry ->
                entry.equals(target.flattenToString(), ignoreCase = true) ||
                    entry.equals(target.flattenToShortString(), ignoreCase = true)
            }
        }
    }

    private lateinit var prefs: AuthPrefs

    override fun onCreate() {
        super.onCreate()
        prefs = AuthPrefs(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (!::prefs.isInitialized) prefs = AuthPrefs(this)
        if (!ChatContextGuard.isPackageAllowed(pkg, prefs.getAllowedPackages())) return

        val notification = sbn.notification ?: return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val extras = notification.extras ?: return
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        val now = System.currentTimeMillis()

        // Prefer MessagingStyle bundle array (captures multi-bubble WA messages accurately)
        val msgTexts = extractMessagingStyleTexts(extras)
        if (msgTexts.isNotEmpty()) {
            for (msg in msgTexts.takeLast(3)) {
                ChatContextStore.updateFromNotification(
                    packageName = pkg,
                    senderName = sender,
                    messageText = msg,
                    timestampMs = now,
                )
            }
            return
        }

        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        val plainText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val body = (bigText?.takeIf { it.isNotBlank() } ?: plainText).orEmpty()
        if (body.isNotBlank()) {
            ChatContextStore.updateFromNotification(
                packageName = pkg,
                senderName = sender,
                messageText = body,
                timestampMs = now,
            )
        }
    }

    private fun extractMessagingStyleTexts(extras: Bundle): List<String> {
        val rawArray = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES, Bundle::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        } ?: return emptyList()

        val out = ArrayList<String>(rawArray.size)
        for (item in rawArray) {
            val bundle = item as? Bundle ?: continue
            val text = bundle.getCharSequence("text")?.toString()?.trim().orEmpty()
            if (text.isNotBlank()) {
                out.add(text)
            }
        }
        return out
    }
}
