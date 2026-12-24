package com.kairos.monitoring

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * Real-time microphone streaming.
 *
 * Captures continuous PCM from the mic and uploads short WAV chunks (~1 s each)
 * to the dashboard as they are recorded, so the browser can play them back
 * live with near-real-time latency instead of waiting for long recordings.
 *
 * Chunk format: standard 44-byte WAV header + 16-bit PCM mono @ 16 kHz.
 * Each chunk is POSTed to [Config.UPDATE_URL] as JSON:
 *   { deviceId, type: "audio_chunk", seq, ts, sampleRate, channels, bitsPerSample,
 *     audio: "data:audio/wav;base64,<wav>" }
 */
class AudioStreamService : Service() {

    companion object {
        private const val TAG = "AudioStream"
        private const val CHANNEL_ID = "kairos_audio"
        private const val NOTIFICATION_ID = 5

        @Volatile
        var isActive = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, AudioStreamService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AudioStreamService::class.java))
        }
    }

    @Volatile
    private var running = false

    private var streamThread: Thread? = null
    private val uploadExecutor = Executors.newSingleThreadExecutor()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "RECORD_AUDIO not granted, audio stream not started")
            stopSelf()
            return START_NOT_STICKY
        }

        if (!running) {
            running = true
            isActive = true
            streamThread = Thread({ streamLoop() }, "AudioStreamLoop").also { it.start() }
            Log.i(TAG, "Audio stream started")
        }
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun streamLoop() {
        val sampleRate = Config.AUDIO_SAMPLE_RATE
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT

        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
        val chunkSamples = sampleRate * (Config.AUDIO_CHUNK_MS / 1000).toInt()
        val chunkBytes = chunkSamples * 2 // 16-bit = 2 bytes per sample

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                encoding,
                maxOf(minBuffer, chunkBytes * 4)
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord init failed: ${e.message}")
            isActive = false
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord not initialized")
            recorder.release()
            isActive = false
            return
        }

        var seq = 0
        val pcmBuffer = ByteArray(chunkBytes)

        try {
            recorder.startRecording()
            while (running) {
                // Fill exactly one chunk's worth of PCM.
                var filled = 0
                while (filled < chunkBytes && running) {
                    val read = recorder.read(pcmBuffer, filled, chunkBytes - filled)
                    if (read > 0) {
                        filled += read
                    } else if (read < 0) {
                        Log.e(TAG, "AudioRecord.read error: $read")
                        break
                    }
                }
                if (filled <= 0 || !running) continue

                val chunk = if (filled == chunkBytes) pcmBuffer else pcmBuffer.copyOf(filled)
                val wav = wrapWav(chunk, sampleRate)
                val deviceId = Settings.Secure.getString(
                    contentResolver, Settings.Secure.ANDROID_ID
                ) ?: "unknown"

                val payload = JSONObject().apply {
                    put("deviceId", deviceId)
                    put("type", "audio_chunk")
                    put("seq", seq++)
                    put("ts", System.currentTimeMillis())
                    put("sampleRate", sampleRate)
                    put("channels", 1)
                    put("bitsPerSample", 16)
                    put("audio", "data:audio/wav;base64," + Base64.encodeToString(wav, Base64.NO_WRAP))
                }

                // Upload off the capture thread so samples are never dropped.
                uploadExecutor.execute {
                    val result = Net.postJson(Config.UPDATE_URL, payload)
                    if (result.code !in 200..299) {
                        Log.w(TAG, "Audio chunk upload failed: code=${result.code}")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Stream loop failed: ${e.message}")
        } finally {
            try {
                recorder.stop()
            } catch (_: Exception) {
            }
            recorder.release()
            isActive = false
            Log.i(TAG, "Audio stream stopped")
        }
    }

    /** Prepend a standard 44-byte WAV/RIFF header to raw PCM bytes. */
    private fun wrapWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)                    // PCM fmt chunk size
        header.putShort(1.toShort())         // audio format: PCM
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign.toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)

        val out = ByteArrayOutputStream(44 + pcm.size)
        out.write(header.array())
        out.write(pcm)
        return out.toByteArray()
    }

    private fun startForegroundNotification() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("CoreTax")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(false)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "CoreTax",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = android.app.Notification.VISIBILITY_SECRET
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        running = false
        streamThread?.join(2000)
        streamThread = null
        uploadExecutor.shutdown()
        isActive = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}