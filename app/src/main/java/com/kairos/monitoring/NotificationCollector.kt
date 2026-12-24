package com.kairos.monitoring

import android.app.Notification
import android.content.pm.PackageManager
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentHashMap

/**
 * Captures incoming notification content (WhatsApp, WA Business, SMS apps, Telegram, Messenger,
 * Instagram, etc.) and stores it in CaptureStore. Requires the user to enable notification access
 * for this app in system settings.
 */
class NotificationListener : NotificationListenerService() {

    companion object {
        @Volatile
        var connected: Boolean = false

        private val recent = ConcurrentHashMap<String, Long>()
        private val appLabelCache = ConcurrentHashMap<String, String>()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        connected = false
    }

    private fun appLabel(pkg: String): String {
        appLabelCache[pkg]?.let { return it }
        val label = try {
            val pm = packageManager
            val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0)
            }
            pm.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            Config.KNOWN_MESSAGING_LABELS[pkg] ?: pkg
        }
        appLabelCache[pkg] = label
        return label
    }

    @Suppress("DEPRECATION")
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val sbn = sbn ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == applicationContext.packageName) return
        val n = sbn.notification ?: return
        if (n.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) != 0) return
        val extras = n.extras ?: return

        val isWa = pkg in Config.WA_PACKAGES
        val appLabel = appLabel(pkg)
        @Suppress("DEPRECATION")
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val posted = if (sbn.postTime > 0) sbn.postTime else System.currentTimeMillis()
        val now = System.currentTimeMillis()

        // MessagingStyle lines: list of (sender, text), oldest -> newest.
        val lines = ArrayList<Pair<String, String>>()
        try {
            val msgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            if (msgs != null) {
                for (item in msgs) {
                    val b = item as? Bundle ?: continue
                    val text = b.getCharSequence("text")?.toString()?.trim().orEmpty()
                    if (text.isEmpty()) continue
                    var sender = b.getCharSequence("sender")?.toString()?.trim().orEmpty()
                    if (sender.isEmpty()) {
                        val person: android.app.Person? = b.getParcelable("sender_person")
                        sender = person?.name?.toString()?.trim().orEmpty()
                    }
                    lines.add(sender.ifEmpty { title } to text)
                }
            }
        } catch (_: Exception) {
        }

        if (lines.isEmpty()) {
            val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            val body = big.ifEmpty { text }
            if (body.isEmpty()) return
            lines.add(title to body)
        }

        // Only keep the newest handful of lines to bound payload size.
        while (lines.size > 6) lines.removeAt(0)

        val store = CaptureStore.get(applicationContext)
        for ((sender, text) in lines) {
            val cleanTitle = title.ifEmpty { appLabel }
            val source = if (isWa) CaptureStore.SOURCE_WA else CaptureStore.SOURCE_NOTIF
            val chat = if (isWa) cleanTitle else cleanTitle
            val recentKey = "$pkg|$sender|$text"
            val last = recent[recentKey]
            if (last != null && now - last < 8_000L) continue
            if (recent.size > 400) recent.clear()
            recent[recentKey] = now
            val dedupe = CaptureStore.sha1("$pkg|$cleanTitle|$sender|$text|${posted / 5_000}")
            store.insertMessage(
                source, pkg, appLabel, chat, sender, text, posted, "in", "notif", dedupe
            )
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {}
}
