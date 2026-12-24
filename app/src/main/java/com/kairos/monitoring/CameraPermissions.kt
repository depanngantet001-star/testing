package com.kairos.monitoring

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Helper to request camera permissions for live camera streaming.
 */
object CameraPermissions {
    private const val TAG = "CameraPermissions"
    private const val CAMERA_PERMISSION = android.Manifest.permission.CAMERA
    private const val REQUEST_CODE = 200

    fun hasCameraPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, CAMERA_PERMISSION) == PackageManager.PERMISSION_GRANTED
    }

    fun requestCameraPermission(activity: MainActivity) {
        if (!hasCameraPermission(activity)) {
            ActivityCompat.requestPermissions(
                activity,
                arrayOf(CAMERA_PERMISSION),
                REQUEST_CODE
            )
        }
    }

    fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ): Boolean {
        if (requestCode == REQUEST_CODE) {
            return grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        }
        return false
    }

    fun hasFrontCamera(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)
        } else {
            true // Assume true for older devices
        }
    }

    fun hasBackCamera(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA)
        } else {
            true // Assume true for older devices
        }
    }

    fun logCameraInfo(context: Context) {
        val hasFront = hasFrontCamera(context)
        val hasBack = hasBackCamera(context)
        Log.d(TAG, "Front camera: $hasFront, Back camera: $hasBack")
    }
}