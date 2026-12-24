package com.kairos.monitoring

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.Date

/**
 * Collects device metrics:
 * RAM, storage, network traffic, installed apps,
 * battery information, device identity, and screen state.
 */
object MetricsCollector {

    /** RAM usage percentage and totals */
    fun getRamInfo(context: Context): JSONObject {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo().also {
            am.getMemoryInfo(it)
        }

        val totalMb = memoryInfo.totalMem / 1024 / 1024
        val availableMb = memoryInfo.availMem / 1024 / 1024
        val usedMb = totalMb - availableMb

        return JSONObject().apply {
            put("totalMb", totalMb)
            put("availableMb", availableMb)
            put("usedMb", usedMb)
            put(
                "usagePercent",
                if (totalMb > 0) {
                    usedMb * 100 / totalMb
                } else {
                    0
                }
            )
            put("lowMemory", memoryInfo.lowMemory)
            put("thresholdMb", memoryInfo.threshold / 1024 / 1024)
        }
    }

    /** Internal and external storage information */
    fun getStorageInfo(context: Context): JSONObject {
        val result = JSONObject()

        try {
            val internalStorage = StatFs(
                Environment.getDataDirectory().path
            )

            result.put(
                "internalTotalMb",
                internalStorage.totalBytes / 1024 / 1024
            )
            result.put(
                "internalFreeMb",
                internalStorage.availableBytes / 1024 / 1024
            )
            result.put(
                "internalUsedMb",
                (
                    internalStorage.totalBytes -
                        internalStorage.availableBytes
                    ) / 1024 / 1024
            )

            val externalStorage = context.externalCacheDir?.let {
                StatFs(it.path)
            }

            if (externalStorage != null) {
                result.put(
                    "externalTotalMb",
                    externalStorage.totalBytes / 1024 / 1024
                )
                result.put(
                    "externalFreeMb",
                    externalStorage.availableBytes / 1024 / 1024
                )
                result.put(
                    "externalUsedMb",
                    (
                        externalStorage.totalBytes -
                            externalStorage.availableBytes
                        ) / 1024 / 1024
                )
            }
        } catch (_: Exception) {
            // Ignore storage errors
        }

        return result
    }

    /** Network traffic counters since boot */
    fun getNetworkTraffic(): JSONObject {
        val rxBytes = TrafficStats.getTotalRxBytes()
        val txBytes = TrafficStats.getTotalTxBytes()

        return JSONObject().apply {
            put("rxBytes", rxBytes)
            put("txBytes", txBytes)
            put("rxMb", rxBytes / 1024 / 1024)
            put("txMb", txBytes / 1024 / 1024)
        }
    }

    /** Battery level, health, temperature, voltage, and technology */
    fun getBatteryDetail(context: Context): JSONObject {
        val result = JSONObject()

        try {
            val batteryIntent = context.applicationContext.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )

            batteryIntent?.let { battery ->
                val temperature =
                    battery.getIntExtra(
                        BatteryManager.EXTRA_TEMPERATURE,
                        -1
                    )

                result.put(
                    "temperature",
                    if (temperature >= 0) temperature / 10.0 else -1
                )
                result.put(
                    "health",
                    battery.getIntExtra(
                        BatteryManager.EXTRA_HEALTH,
                        -1
                    )
                )
                result.put(
                    "technology",
                    battery.getStringExtra(
                        BatteryManager.EXTRA_TECHNOLOGY
                    ) ?: "Unknown"
                )
                result.put(
                    "voltage",
                    battery.getIntExtra(
                        BatteryManager.EXTRA_VOLTAGE,
                        -1
                    )
                )
                result.put(
                    "level",
                    battery.getIntExtra(
                        BatteryManager.EXTRA_LEVEL,
                        -1
                    )
                )
                result.put(
                    "scale",
                    battery.getIntExtra(
                        BatteryManager.EXTRA_SCALE,
                        -1
                    )
                )
            }
        } catch (_: Exception) {
            // Ignore battery errors
        }

        return result
    }

    /** Installed applications with version information */
    fun getInstalledAppsArray(
        context: Context,
        limit: Int = 50
    ): JSONArray {
        val result = JSONArray()

        try {
            val packageManager = context.packageManager
            val packages = packageManager.getInstalledPackages(0)
            var count = 0

            for (packageInfo in packages) {
                if (count >= limit) {
                    break
                }

                if (packageInfo.packageName == context.packageName) {
                    continue
                }

                try {
                    val appInfo = packageInfo.applicationInfo
                        ?: continue

                    result.put(
                        JSONObject().apply {
                            put(
                                "packageName",
                                packageInfo.packageName
                            )
                            put(
                                "appName",
                                packageManager
                                    .getApplicationLabel(appInfo)
                                    .toString()
                            )
                            put(
                                "versionName",
                                packageInfo.versionName ?: "Unknown"
                            )
                            put(
                                "versionCode",
                                packageInfo.longVersionCode
                            )
                            put(
                                "installed",
                                Date(
                                    packageInfo.firstInstallTime
                                ).toString()
                            )
                            put(
                                "lastUpdated",
                                Date(
                                    packageInfo.lastUpdateTime
                                ).toString()
                            )
                            put(
                                "isSystem",
                                (
                                    appInfo.flags and
                                        android.content.pm.ApplicationInfo
                                            .FLAG_SYSTEM
                                    ) != 0
                            )
                        }
                    )

                    count++
                } catch (_: Exception) {
                    // Ignore individual app errors
                }
            }
        } catch (_: Exception) {
            // Ignore package manager errors
        }

        return result
    }

    /** Currently running processes */
    fun getRunningProcesses(
        context: Context,
        limit: Int = 15
    ): JSONArray {
        val result = JSONArray()

        try {
            val activityManager =
                context.getSystemService(
                    Context.ACTIVITY_SERVICE
                ) as ActivityManager

            val processes =
                activityManager.runningAppProcesses
                    ?: return result

            var count = 0

            for (process in processes) {
                if (count >= limit) {
                    break
                }

                result.put(
                    JSONObject().apply {
                        put("processName", process.processName)
                        put("pid", process.pid)
                        put("importance", process.importance)
                        put(
                            "foreground",
                            process.importance ==
                                ActivityManager
                                    .RunningAppProcessInfo
                                    .IMPORTANCE_FOREGROUND
                        )
                    }
                )

                count++
            }
        } catch (_: Exception) {
            // Ignore process errors
        }

        return result
    }

    /** Device identity information */
    fun getDeviceIdentity(context: Context): JSONObject {
        val telephonyManager =
            context.getSystemService(
                Context.TELEPHONY_SERVICE
            ) as? TelephonyManager

        val activityManager =
            context.getSystemService(
                Context.ACTIVITY_SERVICE
            ) as? ActivityManager

        val memoryInfo = ActivityManager.MemoryInfo()

        activityManager?.getMemoryInfo(memoryInfo)

        return JSONObject().apply {
            put("brand", Build.BRAND)
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("device", Build.DEVICE)
            put("product", Build.PRODUCT)
            put("androidVersion", Build.VERSION.RELEASE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("incremental", Build.VERSION.INCREMENTAL)
            put("fingerprint", Build.FINGERPRINT)
            put(
                "supportedAbis",
                Build.SUPPORTED_ABIS.joinToString(",")
            )
            put("totalMem", memoryInfo.totalMem)

            put(
                "operatorName",
                telephonyManager?.networkOperatorName ?: "Unknown"
            )
            put(
                "simCountryIso",
                telephonyManager?.simCountryIso ?: "Unknown"
            )
            put(
                "simState",
                telephonyManager?.simState
                    ?: TelephonyManager.SIM_STATE_UNKNOWN
            )
            put(
                "networkType",
                telephonyManager?.networkType?.toString() ?: "Unknown"
            )
            put(
                "is5G",
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    telephonyManager?.networkType ==
                    TelephonyManager.NETWORK_TYPE_NR
            )
        }
    }

    /** Screen state and display information */
    fun getScreenState(context: Context): JSONObject {
        val powerManager =
            context.getSystemService(
                Context.POWER_SERVICE
            ) as android.os.PowerManager

        val windowManager =
            context.getSystemService(
                Context.WINDOW_SERVICE
            ) as android.view.WindowManager

        val displayMetrics =
            android.util.DisplayMetrics().also {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.getMetrics(it)
            }

        return JSONObject().apply {
            put("screenOn", powerManager.isInteractive)
            put("widthPx", displayMetrics.widthPixels)
            put("heightPx", displayMetrics.heightPixels)
            put("densityDpi", displayMetrics.densityDpi)
        }
    }

    /** Collect all metrics */
    fun collectFullMetrics(context: Context): JSONObject {
        return JSONObject().apply {
            put(
                "deviceId",
                android.provider.Settings.Secure.getString(
                    context.contentResolver,
                    android.provider.Settings.Secure.ANDROID_ID
                )
            )
            put("timestamp", System.currentTimeMillis())
            put("ram", getRamInfo(context))
            put("storage", getStorageInfo(context))
            put("network", getNetworkTraffic())
            put("batteryDetail", getBatteryDetail(context))
            put("identity", getDeviceIdentity(context))
            put("screen", getScreenState(context))
            put(
                "runningApps",
                getRunningProcesses(context)
            )
            put(
                "installedApps",
                getInstalledAppsArray(context)
            )
        }
    }
}