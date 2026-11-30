package com.shubham.silentzone.engine

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.shubham.silentzone.data.ZoneRepository

object WakeTriggerRegistrar {

    private const val PROXIMITY_ACTION = "com.shubham.silentzone.ACTION_PROXIMITY_ALERT"
    private const val PASSIVE_LOCATION_ACTION = "com.shubham.silentzone.ACTION_PASSIVE_LOCATION"

    @SuppressLint("MissingPermission")
    fun syncOsWakeTriggers(context: Context) {
        val repo = ZoneRepository(context)
        val enabledRules = repo.getRules().filter { it.isEnabled }

        // 1. OS-level Wi-Fi connect wakeup (only schedules if not already pending)
        WifiWakeJobService.scheduleWifiWake(context)

        // 2. OS-level 40m Micro-Location Proximity Alert
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val hasFine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        val locRules = if (hasFine) {
            enabledRules.filter {
                it.isLocationTriggerActive() && it.latitude != null && it.longitude != null
            }.take(15)
        } else {
            emptyList()
        }

        // Re-registering an alert while the phone is already inside the fence makes Android fire it again
        // immediately -> evaluate -> re-register -> ... So only touch the alerts when something changed.
        // Alerts are wiped on reboot, hence the boot count is part of the signature.
        val bootCount = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        }.getOrDefault(0)
        val signature = "v6.1;boot=$bootCount;" + locRules.joinToString("|") {
            "${it.id}:${it.latitude}:${it.longitude}:${it.radiusMeters}"
        }
        val prefs = context.getSharedPreferences("silentzone_wake_prefs", Context.MODE_PRIVATE)
        if (prefs.getString("proximity_sig", null) == signature) return

        // Clear old proximity alerts for up to 15 rules
        for (i in 0 until 15) {
            val pi = buildProximityPendingIntent(context, 8000 + i, PendingIntent.FLAG_NO_CREATE)
            if (pi != null) {
                runCatching { lm.removeProximityAlert(pi) }
                pi.cancel()
            }
        }

        locRules.forEachIndexed { idx, rule ->
            val pi = buildProximityPendingIntent(context, 8000 + idx, PendingIntent.FLAG_UPDATE_CURRENT)
            if (pi != null) {
                runCatching {
                    lm.addProximityAlert(
                        rule.latitude!!,
                        rule.longitude!!,
                        rule.radiusMeters.coerceAtLeast(40f),
                        -1L,
                        pi
                    )
                }
            }
        }

        // 3. Zero-battery OS Passive Location wake (delivers fresh Location directly to killed receiver)
        val oldPassivePi = buildLocationPendingIntent(context, PASSIVE_LOCATION_ACTION, 8099, PendingIntent.FLAG_NO_CREATE)
        if (oldPassivePi != null) {
            runCatching { lm.removeUpdates(oldPassivePi) }
            oldPassivePi.cancel()
        }
        if (locRules.isNotEmpty()) {
            val passivePi = buildLocationPendingIntent(context, PASSIVE_LOCATION_ACTION, 8099, PendingIntent.FLAG_UPDATE_CURRENT)
            if (passivePi != null) {
                runCatching {
                    lm.requestLocationUpdates(
                        LocationManager.PASSIVE_PROVIDER,
                        15_000L,
                        0f,
                        passivePi
                    )
                }
            }
        }

        prefs.edit().putString("proximity_sig", signature).apply()
    }

    private fun buildProximityPendingIntent(
        context: Context,
        requestCode: Int,
        extraFlag: Int
    ): PendingIntent? = buildLocationPendingIntent(context, PROXIMITY_ACTION, requestCode, extraFlag)

    private fun buildLocationPendingIntent(
        context: Context,
        actionName: String,
        requestCode: Int,
        extraFlag: Int
    ): PendingIntent? {
        val intent = Intent(context, ZoneTriggerReceiver::class.java).apply {
            action = actionName
        }
        val mutability = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            extraFlag or mutability
        )
    }
}
