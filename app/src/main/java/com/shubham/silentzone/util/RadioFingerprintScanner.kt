package com.shubham.silentzone.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

data class RadioSnapshot(
    val isWifiConnected: Boolean,
    val cellSignatures: List<String>,
    val wifiBssid: String?,
    val wifiSsid: String?,
    val isSystemLocationEnabled: Boolean = false,
    val wifiNetworkSignature: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null
)

object RadioFingerprintScanner {

    @Volatile
    private var lastFreshCoords: Triple<Double, Double, Long>? = null

    fun recordFreshLocation(location: Location?) {
        if (location != null) {
            val now = System.currentTimeMillis()
            val fixAgeMs = now - location.time
            if (fixAgeMs <= 30_000L) {
                lastFreshCoords = Triple(location.latitude, location.longitude, now)
            }
        }
    }

    fun getFreshCachedLocation(maxAgeMs: Long = 10_000L): Pair<Double, Double>? {
        val mem = lastFreshCoords ?: return null
        return if (System.currentTimeMillis() - mem.third <= maxAgeMs) {
            Pair(mem.first, mem.second)
        } else {
            null
        }
    }

    fun isLocationEnabled(context: Context): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    @Suppress("DEPRECATION")
    private fun findConnectedWifiNetwork(cm: ConnectivityManager): android.net.Network? {
        val active = cm.activeNetwork
        if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            return active
        }
        return cm.allNetworks.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    fun isConnectedToWifi(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            findConnectedWifiNetwork(cm) != null
        }.getOrDefault(false)
    }


    @Suppress("DEPRECATION")
    fun getBestLastKnownLocation(context: Context, maxAgeMs: Long = 120_000L): Pair<Double, Double>? {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse || !isLocationEnabled(context)) return null
        return runCatching {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
                add(LocationManager.GPS_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
                add(LocationManager.PASSIVE_PROVIDER)
            }
            val now = System.currentTimeMillis()
            var best: Location? = null
            for (p in providers) {
                if (runCatching { lm.isProviderEnabled(p) }.getOrDefault(false)) {
                    val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
                    if (now - loc.time > maxAgeMs) continue
                    if (best == null ||
                        loc.time > best.time + 15_000L ||
                        (kotlin.math.abs(loc.time - best.time) <= 15_000L && loc.accuracy < best.accuracy)
                    ) {
                        best = loc
                    }
                }
            }
            val mem = lastFreshCoords
            val memValid = mem != null && (now - mem.third) <= maxAgeMs
            when {
                memValid && (best == null || mem!!.third >= best.time) -> Pair(mem!!.first, mem.second)
                best != null -> Pair(best.latitude, best.longitude)
                else -> null
            }
        }.getOrNull()
    }

    /**
     * @param includeLocation false = skip the (slow, blocking) cell-tower and GPS lookups. The background
     * evaluator passes false when no enabled zone uses the location trigger.
     */
    fun captureCurrentEnvironment(context: Context, includeLocation: Boolean = true): RadioSnapshot {
        val wifiConnected = isConnectedToWifi(context)
        val locOn = isLocationEnabled(context)
        val netSig = if (wifiConnected) getWifiNetworkSignature(context) else null
        val cells = if (locOn && includeLocation) getActiveCellSignatures(context) else emptyList()
        val (bssid, ssid) = if (locOn) getConnectedWifiInfo(context) else Pair(null, null)
        val coords = if (locOn && includeLocation) getBestLastKnownLocation(context) else null
        return RadioSnapshot(wifiConnected, cells, bssid, ssid, locOn, netSig, coords?.first, coords?.second)
    }

    fun getWifiNetworkSignature(context: Context): String? {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = findConnectedWifiNetwork(cm) ?: return null
            val caps = cm.getNetworkCapabilities(network) ?: return null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
            val lp: LinkProperties = cm.getLinkProperties(network) ?: return null

            val gateways = lp.routes
                .filter { it.isDefaultRoute && it.gateway != null }
                .mapNotNull { it.gateway?.hostAddress }
                .sorted()
                .joinToString(",")

            val subnets = lp.linkAddresses
                .mapNotNull { la ->
                    val addr = la.address?.hostAddress ?: return@mapNotNull null
                    if (addr.contains(":")) null else "$addr/${la.prefixLength}"
                }
                .map { cidr ->
                    val parts = cidr.split("/")
                    val octets = parts[0].split(".")
                    if (octets.size == 4) "${octets[0]}.${octets[1]}.${octets[2]}.0/${parts[1]}" else cidr
                }
                .distinct()
                .sorted()
                .joinToString(",")

            val dnsList = lp.dnsServers
                .mapNotNull { it.hostAddress }
                .filter { !it.contains(":") }
                .sorted()
                .joinToString(",")

            val raw = "GW=$gateways|SUB=$subnets|DNS=$dnsList"
            if (gateways.isBlank() && subnets.isBlank()) null else raw
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    fun requestFreshLocationAsync(context: Context, callback: (Pair<Double, Double>?) -> Unit) {
        resolveFreshCoords(context, callback)
    }

    @Suppress("DEPRECATION")
    fun requestFreshLocationBlocking(context: Context, timeoutMs: Long = 4_500L): Pair<Double, Double>? {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if ((!hasFine && !hasCoarse) || !isLocationEnabled(context)) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return getBestLastKnownLocation(context)

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)
            ) add(LocationManager.FUSED_PROVIDER)
            if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.NETWORK_PROVIDER)
            }
            if (runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.GPS_PROVIDER)
            }
        }
        if (providers.isEmpty()) return getBestLastKnownLocation(context)

        val deadline = System.currentTimeMillis() + timeoutMs
        for (provider in providers) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining < 400L) break
            val latch = java.util.concurrent.CountDownLatch(1)
            val cancelSignal = android.os.CancellationSignal()
            var result: Pair<Double, Double>? = null
            val started = runCatching {
                lm.getCurrentLocation(provider, cancelSignal, ContextCompat.getMainExecutor(context)) { loc ->
                    if (loc != null && (System.currentTimeMillis() - loc.time) <= 30_000L) {
                        recordFreshLocation(loc)
                        result = Pair(loc.latitude, loc.longitude)
                    }
                    latch.countDown()
                }
                true
            }.getOrDefault(false)
            if (started) {
                val finished = runCatching {
                    latch.await(remaining, java.util.concurrent.TimeUnit.MILLISECONDS)
                }.getOrDefault(false)
                if (!finished) runCatching { cancelSignal.cancel() }
                if (result != null) return result
            }
        }
        return getBestLastKnownLocation(context, maxAgeMs = 20_000L)
    }

    @Suppress("DEPRECATION")
    private fun resolveFreshCoords(context: Context, callback: (Pair<Double, Double>?) -> Unit) {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if ((!hasFine && !hasCoarse) || !isLocationEnabled(context)) {
            callback(null)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val provider = when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false) ->
                        LocationManager.FUSED_PROVIDER
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
                    else -> LocationManager.GPS_PROVIDER
                }
                lm.getCurrentLocation(provider, null, ContextCompat.getMainExecutor(context)) { loc ->
                    recordFreshLocation(loc)
                    val coords = loc?.let { Pair(it.latitude, it.longitude) } ?: getBestLastKnownLocation(context)
                    callback(coords)
                }
            }.onFailure { callback(getBestLastKnownLocation(context)) }
        } else {
            callback(getBestLastKnownLocation(context))
        }
    }

    fun captureFreshEnvironmentAsync(context: Context, onResult: (RadioSnapshot) -> Unit) {
        val wifiConnected = isConnectedToWifi(context)
        val locOn = isLocationEnabled(context)
        val (bssid, ssid) = getConnectedWifiInfo(context)
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

        if (!hasFine && !hasCoarse) {
            onResult(RadioSnapshot(wifiConnected, emptyList(), bssid, ssid, locOn))
            return
        }

        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                tm.requestCellInfoUpdate(
                    ContextCompat.getMainExecutor(context),
                    object : TelephonyManager.CellInfoCallback() {
                        override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                            val parsed = parseCellInfoList(cellInfo).ifEmpty {
                                getActiveCellSignatures(context)
                            }
                            resolveFreshCoords(context) { c ->
                                onResult(RadioSnapshot(wifiConnected, parsed, bssid, ssid, locOn, getWifiNetworkSignature(context), c?.first, c?.second))
                            }
                        }

                        override fun onError(errorCode: Int, detail: Throwable?) {
                            resolveFreshCoords(context) { c ->
                                onResult(RadioSnapshot(wifiConnected, getActiveCellSignatures(context), bssid, ssid, locOn, getWifiNetworkSignature(context), c?.first, c?.second))
                            }
                        }
                    }
                )
            }.onFailure {
                val c = getBestLastKnownLocation(context); onResult(RadioSnapshot(wifiConnected, getActiveCellSignatures(context), bssid, ssid, locOn, getWifiNetworkSignature(context), c?.first, c?.second))
            }
        } else {
            val c = getBestLastKnownLocation(context); onResult(RadioSnapshot(wifiConnected, getActiveCellSignatures(context), bssid, ssid, locOn, getWifiNetworkSignature(context), c?.first, c?.second))
        }
    }

    @Suppress("DEPRECATION")
    fun getActiveCellSignatures(context: Context): List<String> {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return emptyList()

        return runCatching {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            parseCellInfoList(tm.allCellInfo ?: emptyList())
        }.getOrDefault(emptyList())
    }

    private fun parseCellInfoList(allCells: List<CellInfo>): List<String> {
        val signatures = linkedSetOf<String>()
        for (info in allCells) {
            when (info) {
                is CellInfoLte -> {
                    val id: CellIdentityLte = info.cellIdentity
                    if (id.ci != Int.MAX_VALUE && id.ci > 0) {
                        signatures.add("LTE:${id.mccString}-${id.mncString}-${id.tac}-${id.ci}")
                    }
                }
                is CellInfoWcdma -> {
                    val id: CellIdentityWcdma = info.cellIdentity
                    if (id.cid != Int.MAX_VALUE && id.cid > 0) {
                        signatures.add("WCDMA:${id.mccString}-${id.mncString}-${id.lac}-${id.cid}")
                    }
                }
                is CellInfoGsm -> {
                    val id: CellIdentityGsm = info.cellIdentity
                    if (id.cid != Int.MAX_VALUE && id.cid > 0) {
                        signatures.add("GSM:${id.mccString}-${id.mncString}-${id.lac}-${id.cid}")
                    }
                }
                else -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info is CellInfoNr) {
                        val id = info.cellIdentity as? CellIdentityNr
                        if (id != null && id.nci != Long.MAX_VALUE && id.nci > 0L) {
                            signatures.add("NR:${id.mccString}-${id.mncString}-${id.tac}-${id.nci}")
                        }
                    }
                }
            }
        }
        return signatures.take(4).toList()
    }

    @Suppress("DEPRECATION")
    fun getConnectedWifiInfo(context: Context): Pair<String?, String?> {
        return runCatching {
            var wifiInfo: WifiInfo? = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val wifiNet = findConnectedWifiNetwork(cm)
                val caps = if (wifiNet != null) cm.getNetworkCapabilities(wifiNet) else null
                wifiInfo = caps?.transportInfo as? WifiInfo
            }
            if (wifiInfo == null) {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiInfo = wm.connectionInfo
            }
            val bssid = wifiInfo?.bssid?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
            val rawSsid = wifiInfo?.ssid?.removePrefix("\"")?.removeSuffix("\"")
            val ssid = rawSsid?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
            Pair(bssid, ssid)
        }.getOrDefault(Pair(null, null))
    }
}
