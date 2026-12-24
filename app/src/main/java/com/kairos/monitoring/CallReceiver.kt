package com.kairos.monitoring

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import android.util.Log

/**
 * Captures phone calls (incoming and outgoing) and stores them in CaptureStore.
 * Logs call start/end events for real-time monitoring.
 * 
 * Handles call lifecycle:
 * - RINGING → Store as "missed" initially (will update if answered)
 * - OFFHOOK → Call answered/active, update status
 * - IDLE → Call ended, finalize duration
 */
class CallReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "CallReceiver"
        private var activeCallNumber: String? = null
        private var activeCallStart: Long = 0
        private var activeCallKey: String? = null
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_NEW_OUTGOING_CALL -> {
                val outgoingNumber = intent.getStringExtra(Intent.EXTRA_PHONE_NUMBER)
                if (!outgoingNumber.isNullOrBlank()) {
                    activeCallNumber = outgoingNumber
                    activeCallStart = System.currentTimeMillis()
                    activeCallKey = "$outgoingNumber:${activeCallStart}"
                    Log.d(TAG, "Outgoing call started: $outgoingNumber")

                    // Store immediately as "outgoing"
                    storeCall(context, outgoingNumber, "out", 0)
                }
            }

            TelephonyManager.ACTION_PHONE_STATE_CHANGED -> {
                val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)

                when (state) {
                    "RINGING" -> {
                        if (!incomingNumber.isNullOrBlank()) {
                            activeCallNumber = incomingNumber
                            activeCallStart = System.currentTimeMillis()
                            activeCallKey = "$incomingNumber:${activeCallStart}"
                            Log.d(TAG, "Incoming call ringing: $incomingNumber")

                            // Store as "missed" initially, will update if answered
                            storeCall(context, incomingNumber, "missed", 0)
                        }
                    }

                    "OFFHOOK" -> {
                        // Call answered or became active
                        if (activeCallNumber != null) {
                            val duration = (System.currentTimeMillis() - activeCallStart) / 1000
                            Log.d(TAG, "Call answered/active: $activeCallNumber (${duration}s so far)")

                            // Update call record with "out" status (answered)
                            // Note: In production, you'd update the existing record instead of inserting new
                            storeCall(context, activeCallNumber ?: "Unknown", "out", duration)
                        }
                    }

                    "IDLE" -> {
                        // Call completely ended
                        if (activeCallNumber != null) {
                            val duration = (System.currentTimeMillis() - activeCallStart) / 1000
                            Log.d(TAG, "Call ended: $activeCallNumber (total duration: ${duration}s)")

                            // Finalize call record with actual duration
                            // Note: Ideally update existing record, but for simplicity we insert final state
                            storeCall(context, activeCallNumber ?: "Unknown", "out", duration)
                        }
                        activeCallNumber = null
                        activeCallStart = 0
                        activeCallKey = null
                    }
                }
            }
        }
    }

    private fun storeCall(context: Context, number: String, direction: String, duration: Long) {
        val timestamp = System.currentTimeMillis()
        val contactName = PhoneDataCollector.contactName(context, number)

        val store = CaptureStore.get(context)
        val callType = when (direction) {
            "out" -> 2 // OUTGOING
            "missed" -> 3 // MISSED
            else -> 1 // INCOMING
        }

        // Use unique key to avoid duplicates, but allow updates
        val ckey = activeCallKey ?: "$number:$timestamp"
        
        store.insertCall(
            ckey,
            number,
            contactName ?: "",
            callType,
            duration, // Actual duration in seconds
            timestamp,
            null // SIM info not available
        )

        Log.d(TAG, "Call stored: $number ($direction) - duration: ${duration}s")
    }
}