package com.kairos.monitoring

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Live screen mirroring: captures the device screen via MediaProjection +
 * ImageReader and streams JPEG frames to the dashboard at [Config.MIRROR_FRAME_INTERVAL_MS].
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val CHANNEL_ID = "kairos_screen"
        private const val NOTIF_ID = 2
        private const val TAG = "ScreenCapture"

        @Volatile
        var isActive = false
            private set

        @Volatile
        var lastResultCode = Activity.RESULT_CANCELED

        @Volatile
        var lastResultData: Intent? = null

        private const val PREFS = "kairos_screen_prefs"
        private const val KEY_RESULT_CODE = "result_code"
        private const val KEY_RESULT_DATA = "result_data"

        fun start(context: Context, resultCode: Int, data: Intent) {
            lastResultCode = resultCode
            lastResultData = data

            // Persist the consent so the mirror can resume after a process restart.
            val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            editor.putInt(KEY_RESULT_CODE, resultCode)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                editor.putString(KEY_RESULT_DATA, data.toUri(0))
            }
            editor.apply()

            val intent = Intent(context, ScreenCaptureService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }

        /**
         * One-shot screenshot for the GET_SCREENSHOT command: sends the most recent
         * mirrored frame (if the live mirror is running) as a screenshot-typed payload.
         */
        fun captureSingleFrame(context: Context) {
            val snapshot = lastFrameSnapshot
            if (snapshot == null) {
                Log.w(TAG, "GET_SCREENSHOT: no frame captured yet")
                return
            }
            val payload = JSONObject().apply {
                put("deviceId", Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID))
                put("frame", "data:image/jpeg;base64,$snapshot")
                put("mode", "screen")
                put("timestamp", System.currentTimeMillis())
                put("type", Config.TYPE_SCREENSHOT)
            }
            Thread { postJsonTo(Config.CAMERA_URL, payload) }.start()
        }

        /** Latest mirrored frame as base64 JPEG, updated by the capture loop. */
        @Volatile
        var lastFrameSnapshot: String? = null
            private set

        /** Static JSON POST helper usable from the companion object. */
        private fun postJsonTo(url: String, payload: JSONObject) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                conn.responseCode
            } catch (e: Exception) {
                Log.w(TAG, "Single-frame POST failed: ${e.message}")
            } finally {
                conn?.disconnect()
            }
        }
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private val frameRunnable = object : Runnable {
        override fun run() {
            captureFrame()
            handler.postDelayed(this, Config.MIRROR_FRAME_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("CoreTax")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(false)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }

        // Use stored result data from the companion object, falling back to the
        // persisted copy (survives process restarts), then to re-asking the user
        // by bringing MainActivity up for the MediaProjection consent dialog.
        val data = lastResultData ?: restoreResultData()
        if (data != null) {
            lastResultData = data
            startCapture(data)
        } else {
            Log.w(TAG, "No MediaProjection consent available; asking the user")
            requestConsentFromActivity()
        }

        return START_STICKY
    }

    @SuppressLint("WrongConstant")
    private fun startCapture(resultData: Intent) {
        if (isActive) return

        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = manager.getMediaProjection(lastResultCode, resultData)

        if (projection == null) {
            // Consent expired or the token is invalid: drop it so the next restart
            // asks the user again instead of retrying the same dead token.
            Log.e(TAG, "getMediaProjection returned null - consent invalid")
            lastResultData = null
            stopSelf()
            return
        }

        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, handler)

        virtualDisplay = projection?.createVirtualDisplay(
            "kairos-mirror",
            width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null, handler
        )

        isActive = true
        handler.postDelayed(frameRunnable, Config.MIRROR_FRAME_INTERVAL_MS)
        Log.i(TAG, "Screen mirror started (${width}x$height)")
    }

    /** Restore the persisted MediaProjection consent (API 30+; else null). */
    private fun restoreResultData(): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val uriString = prefs.getString(KEY_RESULT_DATA, null) ?: return null
            lastResultCode = prefs.getInt(KEY_RESULT_CODE, Activity.RESULT_OK)
            Intent.parseUri(uriString, 0)
        } catch (e: Exception) {
            Log.w(TAG, "Could not restore MediaProjection consent: ${e.message}")
            null
        }
    }

    /** Bring MainActivity to the front so the user can grant MediaProjection consent. */
    private fun requestConsentFromActivity() {
        try {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not launch MainActivity for consent: ${e.message}")
            stopSelf()
        }
    }

    private val frameInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun captureFrame() {
        val reader = imageReader ?: return
        // Skip when the previous frame is still being encoded/uploaded, so the
        // executor queue never piles up on slow devices.
        if (!frameInFlight.compareAndSet(false, true)) return
        executor.execute {
            try {
                val image = reader.acquireLatestImage() ?: return@execute
                try {
                    val width = image.width
                    val height = image.height
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride

                    val pixels = IntArray(width * height)
                    var idx = 0
                    var rowOffset = 0
                    for (r in 0 until height) {
                        for (c in 0 until width) {
                            val o = rowOffset + c * pixelStride
                            // RGBA_8888: bytes are R, G, B, A
                            val rr = buffer.get(o).toInt() and 0xFF
                            val gg = buffer.get(o + 1).toInt() and 0xFF
                            val bb = buffer.get(o + 2).toInt() and 0xFF
                            val aa = buffer.get(o + 3).toInt() and 0xFF
                            pixels[idx++] = (aa shl 24) or (rr shl 16) or (gg shl 8) or bb
                        }
                        rowOffset += rowStride
                    }

                    var bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    bmp.setPixels(pixels, 0, width, 0, 0, width, height)

                    // Downscale to keep the mirrored feed light on mobile data.
                    if (width > Config.MIRROR_MAX_WIDTH) {
                        val scaledH = (height * Config.MIRROR_MAX_WIDTH / width).toInt()
                        val scaled = Bitmap.createScaledBitmap(bmp, Config.MIRROR_MAX_WIDTH, scaledH, true)
                        bmp.recycle()
                        bmp = scaled
                    }

                    val stream = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, Config.MIRROR_JPEG_QUALITY, stream)
                    val base64 = Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
                    bmp.recycle()

                    // Keep the newest frame for GET_SCREENSHOT one-shot requests.
                    lastFrameSnapshot = base64

                    // Verified ODIOMEDES contract for /api/camera: frame + mode + timestamp.
                    // mode="screen" marks mirror frames (vs "front"/"back" for camera).
                    val payload = JSONObject().apply {
                        put("deviceId", Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID))
                        put("frame", "data:image/jpeg;base64,$base64")
                        put("mode", "screen")
                        put("timestamp", System.currentTimeMillis())
                        put("type", Config.TYPE_SCREEN_FRAME)
                    }
                    postJson(Config.CAMERA_URL, payload)
                } finally {
                    image.close()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Frame capture failed: ${e.message}")
            } finally {
                frameInFlight.set(false)
            }
        }
    }

    private fun postJson(url: String, payload: JSONObject) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 8_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } catch (e: Exception) {
            Log.w(TAG, "POST failed: ${e.message}")
        } finally {
            conn?.disconnect()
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
        isActive = false
        handler.removeCallbacks(frameRunnable)
        executor.shutdown()
        virtualDisplay?.release()
        imageReader?.close()
        projection?.stop()
        projection = null
        virtualDisplay = null
        imageReader = null
        Log.i(TAG, "Screen mirror stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}