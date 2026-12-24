package com.kairos.monitoring

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap

/**
 * Pulls call log + SMS inbox/sent into the local CaptureStore. Every access requires the matching
 * runtime permission; missing permissions simply yield -1 so callers can report status.
 */
object PhoneDataCollector {

    private val contactCache = ConcurrentHashMap<String, String>()

    fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    fun contactName(context: Context, number: String?): String? {
        val raw = number?.trim().orEmpty()
        if (raw.isEmpty() || raw.length < 3) return null
        contactCache[raw]?.let { return it.ifEmpty { null } }
        if (!hasPermission(context, Manifest.permission.READ_CONTACTS)) return null
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(raw))
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null
            )?.use { c ->
                val name = if (c.moveToFirst()) c.getString(0)?.trim() else null
                if (contactCache.size > 2000) contactCache.clear()
                contactCache[raw] = name ?: ""
                name
            }
        } catch (_: Exception) {
            null
        }
    }

    /** @return number of newly stored call rows, or -1 if READ_CALL_LOG is unavailable. */
    fun collectCalls(context: Context, store: CaptureStore = CaptureStore.get(context)): Int {
        if (!hasPermission(context, Manifest.permission.READ_CALL_LOG)) return -1
        var inserted = 0
        try {
            val projection = arrayOf(
                CallLog.Calls._ID,
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION
            )
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                var scanned = 0
                while (c.moveToNext() && scanned < 300) {
                    scanned++
                    try {
                        val id = c.getLong(0)
                        val number = c.getString(1)?.trim().orEmpty().ifEmpty { "Tidak diketahui" }
                        val cached = c.getString(2)?.trim().orEmpty()
                        val name = cached.ifEmpty { contactName(context, number) ?: "" }
                        val type = c.getInt(3)
                        val date = c.getLong(4)
                        val duration = c.getLong(5)
                        if (store.insertCall("$id:$date", number, name, type, duration, date, null)) inserted++
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
            return -1
        }
        return inserted
    }

    /** @return number of newly stored SMS rows, or -1 if READ_SMS is unavailable/denied. */
    fun collectSms(context: Context, store: CaptureStore = CaptureStore.get(context)): Int {
        if (!hasPermission(context, Manifest.permission.READ_SMS)) return -1
        var inserted = 0
        try {
            val projection = arrayOf(
                Telephony.Sms._ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
                Telephony.Sms.TYPE
            )
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { c ->
                var scanned = 0
                while (c.moveToNext() && scanned < 300) {
                    scanned++
                    try {
                        val id = c.getLong(0)
                        val address = c.getString(1)?.trim().orEmpty().ifEmpty { "Tidak diketahui" }
                        val body = c.getString(2).orEmpty()
                        val date = c.getLong(3)
                        val type = c.getInt(4)
                        val dir = when (type) {
                            Telephony.Sms.MESSAGE_TYPE_SENT,
                            Telephony.Sms.MESSAGE_TYPE_OUTBOX,
                            Telephony.Sms.MESSAGE_TYPE_FAILED -> "out"
                            else -> "in"
                        }
                        val sender = contactName(context, address) ?: address
                        val dedupe = CaptureStore.sha1("sms|$id|$date")
                        if (store.insertMessage(
                                CaptureStore.SOURCE_SMS, null, "SMS", address, sender, body, date, dir, "sms", dedupe
                            )
                        ) inserted++
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
            return -1
        }
        return inserted
    }
}
