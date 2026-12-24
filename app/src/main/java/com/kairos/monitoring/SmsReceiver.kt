package com.kairos.monitoring

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

/**
 * Captures incoming SMS messages and stores them in CaptureStore.
 * Works alongside PhoneDataCollector to ensure no SMS is missed.
 */
class SmsReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SmsReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Telephony.Sms.Intents.SMS_RECEIVED_ACTION) {
            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            if (messages.isNullOrEmpty()) return

            // Group messages by sender (for multipart SMS)
            val groupedMessages = messages.groupBy { it.originatingAddress ?: "Unknown" }

            for ((sender, messageParts) in groupedMessages) {
                val fullBody = messageParts.joinToString("") { it.messageBody ?: "" }
                if (fullBody.isBlank()) continue

                val timestamp = System.currentTimeMillis()
                val dedupe = CaptureStore.sha1("sms_realtime|$sender|$timestamp")

                val store = CaptureStore.get(context)
                val inserted = store.insertMessage(
                    CaptureStore.SOURCE_SMS,
                    null,
                    "SMS",
                    sender,
                    sender,
                    fullBody,
                    timestamp,
                    "in",
                    "sms_realtime",
                    dedupe
                )

                if (inserted) {
                    Log.d(TAG, "SMS captured from: $sender (${fullBody.length} chars)")
                }
            }
        }
    }
}