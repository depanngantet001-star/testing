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
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.util.Size
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs

class CameraService : Service() {

    companion object {
        private const val TAG = "CameraService"
        private const val CHANNEL_ID = "kairos_camera"
        private const val NOTIFICATION_ID = 3
        const val EXTRA_FACING = "extra_facing" // "front" or "back"

        @Volatile
        var isActive = false
            private set

        @Volatile
        var useFrontCamera = true
            private set

        fun start(context: Context, front: Boolean = true) {
            useFrontCamera = front

            val intent = Intent(context, CameraService::class.java)
                .putExtra(EXTRA_FACING, if (front) "front" else "back")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Switch between front and back camera, even while the service is already running. */
        fun setFacing(context: Context, front: Boolean) {
            useFrontCamera = front
            val intent = Intent(context, CameraService::class.java)
                .putExtra(EXTRA_FACING, if (front) "front" else "back")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(
                Intent(context, CameraService::class.java)
            )
        }

        fun switchCamera(context: Context) {
            setFacing(context, !useFrontCamera)
        }
    }

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    // Facing of the camera that is actually open right now (null = none open/opening).
    // Needed because setFacing()/start() update useFrontCamera BEFORE onStartCommand
    // runs, so useFrontCamera alone cannot detect a real front<->back switch.
    private var openFacingFront: Boolean? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    // Single-thread executor so frame uploads never block the camera callback thread.
    private val uploadExecutor = Executors.newSingleThreadExecutor()

    private var deviceId: String = ""

    private val frameRunnable = object : Runnable {
        override fun run() {
            captureFrame()

            if (isActive) {
                backgroundHandler?.postDelayed(
                    this,
                    Config.CAMERA_FRAME_INTERVAL_MS
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        startForegroundNotification()

        if (deviceId.isEmpty()) {
            deviceId = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ANDROID_ID
            ) ?: "unknown"
        }

        if (!hasCameraPermission()) {
            Log.w(TAG, "Camera permission is not granted")
            stopSelf()
            return START_NOT_STICKY
        }

        if (backgroundThread == null) {
            startBackgroundThread()
        }

        // Apply facing requested by a CAMERA_FRONT / CAMERA_BACK command, even if the
        // service is already running (startForegroundService alone would not reopen it).
        val requestedFacing = intent?.getStringExtra(EXTRA_FACING)
        if (requestedFacing != null) {
            useFrontCamera = requestedFacing.equals("front", ignoreCase = true)
        }

        if (cameraDevice != null) {
            // Camera is open: only tear down + reopen when the facing actually changed.
            if (openFacingFront != null && openFacingFront != useFrontCamera) {
                Log.i(TAG, "Switching camera to ${if (useFrontCamera) "front" else "back"}")
                closeCaptureSession()
                cameraDevice?.close()
                cameraDevice = null
                openFacingFront = null
                openCamera()
            }
        } else if (openFacingFront == null) {
            // Nothing open and nothing opening: start the camera.
            openCamera()
        }

        return START_STICKY
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun startBackgroundThread() {
        val thread = HandlerThread("CameraServiceThread")
        thread.start()

        backgroundThread = thread
        backgroundHandler = Handler(thread.looper)
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!hasCameraPermission()) {
            stopSelf()
            return
        }

        val manager = getSystemService(
            Context.CAMERA_SERVICE
        ) as CameraManager

        try {
            val cameraId = selectCameraId(manager)

            if (cameraId == null) {
                Log.e(TAG, "No compatible camera found")
                stopSelf()
                return
            }

            val handler = backgroundHandler

            if (handler == null) {
                Log.e(TAG, "Background handler is unavailable")
                stopSelf()
                return
            }

            openFacingFront = useFrontCamera
            manager.openCamera(
                cameraId,
                cameraStateCallback,
                handler
            )
        } catch (error: SecurityException) {
            Log.e(TAG, "Camera permission error", error)
            stopSelf()
        } catch (error: Exception) {
            Log.e(TAG, "Unable to open camera", error)
            stopSelf()
        }
    }

    private fun selectCameraId(
        manager: CameraManager
    ): String? {
        val requestedFacing =
            if (useFrontCamera) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }

        for (cameraId in manager.cameraIdList) {
            val characteristics =
                manager.getCameraCharacteristics(cameraId)

            val facing = characteristics.get(
                CameraCharacteristics.LENS_FACING
            )

            if (facing == requestedFacing) {
                return cameraId
            }
        }

        return manager.cameraIdList.firstOrNull()
    }

    private val cameraStateCallback =
        object : CameraDevice.StateCallback() {

            override fun onOpened(camera: CameraDevice) {
                cameraDevice = camera
                createCaptureSession(camera)
            }

            override fun onDisconnected(camera: CameraDevice) {
                isActive = false
                camera.close()

                if (cameraDevice == camera) {
                    cameraDevice = null
                }
                openFacingFront = null

                closeCaptureSession()

                // Camera taken away (e.g. by another app): try to reopen it shortly.
                backgroundHandler?.postDelayed({
                    if (cameraDevice == null) {
                        Log.i(TAG, "Reopening camera after disconnect")
                        openCamera()
                    }
                }, 1_000)
            }

            override fun onError(
                camera: CameraDevice,
                error: Int
            ) {
                Log.e(TAG, "Camera error: $error")

                isActive = false
                camera.close()

                if (cameraDevice == camera) {
                    cameraDevice = null
                }

                closeCaptureSession()
                openFacingFront = null
                stopSelf()
            }

            override fun onClosed(camera: CameraDevice) {
                isActive = false
            }
        }

    private fun chooseJpegSize(
        manager: CameraManager,
        cameraId: String
    ): Size {
        val characteristics =
            manager.getCameraCharacteristics(cameraId)

        val map = characteristics.get(
            CameraCharacteristics
                .SCALER_STREAM_CONFIGURATION_MAP
        )

        val supportedSizes =
            map?.getOutputSizes(ImageFormat.JPEG)

        return supportedSizes
            ?.minByOrNull { size ->
                abs(size.width - Config.CAMERA_FRAME_WIDTH) +
                    abs(size.height - Config.CAMERA_FRAME_HEIGHT)
            }
            ?: Size(
                Config.CAMERA_FRAME_WIDTH,
                Config.CAMERA_FRAME_HEIGHT
            )
    }

    private fun createCaptureSession(
        camera: CameraDevice
    ) {
        val manager = getSystemService(
            Context.CAMERA_SERVICE
        ) as CameraManager

        val cameraId = selectCameraId(manager)

        if (cameraId == null) {
            stopSelf()
            return
        }

        try {
            val size = chooseJpegSize(manager, cameraId)

            closeCaptureSession()

            val reader = ImageReader.newInstance(
                size.width,
                size.height,
                ImageFormat.JPEG,
                2
            )

            imageReader = reader

            val handler = backgroundHandler

            reader.setOnImageAvailableListener(
                { imageReader ->
                    processLocalFrame(imageReader)
                },
                handler
            )

            val requestBuilder =
                camera.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE
                ).apply {
                    addTarget(reader.surface)

                    set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest
                            .CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    )

                    set(
                        CaptureRequest.CONTROL_AE_MODE,
                        CaptureRequest
                            .CONTROL_AE_MODE_ON
                    )
                }

            camera.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {

                    override fun onConfigured(
                        session: CameraCaptureSession
                    ) {
                        captureSession = session
                        isActive = true

                        backgroundHandler?.post(
                            frameRunnable
                        )

                        Log.i(
                            TAG,
                            "Camera started locally: " +
                                "${size.width}x${size.height}"
                        )
                    }

                    override fun onConfigureFailed(
                        session: CameraCaptureSession
                    ) {
                        Log.e(TAG, "Camera session configuration failed")
                        stopSelf()
                    }
                },
                handler
            )

            pendingRequestBuilder = requestBuilder
        } catch (error: Exception) {
            Log.e(TAG, "Unable to create camera session", error)
            stopSelf()
        }
    }

    private var pendingRequestBuilder:
        CaptureRequest.Builder? = null

    private fun captureFrame() {
        val session = captureSession
        val requestBuilder = pendingRequestBuilder

        if (!isActive || session == null || requestBuilder == null) {
            return
        }

        try {
            session.capture(
                requestBuilder.build(),
                null,
                backgroundHandler
            )
        } catch (error: Exception) {
            Log.e(TAG, "Unable to capture frame", error)
        }
    }

    private fun processLocalFrame(
        reader: ImageReader
    ) {
        val image = reader.acquireLatestImage()
            ?: return

        try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)

            // JPEG bytes straight from the ImageReader; ship them to the dashboard.
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            val facing = if (useFrontCamera) "front" else "back"
            val id = deviceId

            uploadExecutor.execute {
                // Verified ODIOMEDES contract for /api/camera (bridged to the
                // dashboard's 'camera_frame' socket event): frame + mode + timestamp.
                val payload = JSONObject().apply {
                    put("deviceId", id)
                    put("frame", "data:image/jpeg;base64,$base64")
                    put("mode", facing) // "front" or "back"
                    put("timestamp", System.currentTimeMillis())
                    put("type", Config.TYPE_CAMERA_FRAME)
                }
                val result = Net.postJson(Config.CAMERA_URL, payload)
                if (result.code !in 200..299) {
                    Log.w(TAG, "Camera frame upload failed: code=${result.code} ${result.body}")
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Unable to process local frame", error)
        } finally {
            image.close()
        }
    }

    private fun closeCaptureSession() {
        isActive = false
        backgroundHandler?.removeCallbacks(frameRunnable)

        captureSession?.close()
        captureSession = null

        pendingRequestBuilder = null

        imageReader?.close()
        imageReader = null
    }

    private fun startForegroundNotification() {
        val notification = NotificationCompat.Builder(
            this,
            CHANNEL_ID
        )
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
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            )
        } else {
            startForeground(
                NOTIFICATION_ID,
                notification
            )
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

            getSystemService(
                NotificationManager::class.java
            ).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        closeCaptureSession()

        cameraDevice?.close()
        cameraDevice = null

        uploadExecutor.shutdown()

        backgroundThread?.quitSafely()
        backgroundThread = null
        backgroundHandler = null

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }
}