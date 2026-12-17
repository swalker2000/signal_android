package com.lpkm.signal

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.PatternMatcher
import android.os.SystemClock
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

// Плата поднимает точку доступа Signal-XXXX, пароль как WIFI_AP_PASSWORD в прошивке.
// Показания отдаёт HTTP JSON: http://192.168.4.1/api/state
class WifiBoard(
    context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onWaiting(message: String)
        fun onReady()
        fun onState(json: String)
        fun onText(json: String)
    }

    private val app = context.applicationContext
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val running = AtomicBoolean(false)
    private val jobs = ConcurrentLinkedQueue<String>()
    private var worker: Thread? = null
    private var requested = false
    private var nextRequestAt = 0L
    private var network: Network? = null
    private var ready = false
    private var misses = 0

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(available: Network) {
            network = available
        }

        override fun onLost(lost: Network) {
            if (network == lost) {
                network = null
                ready = false
            }
        }

        override fun onUnavailable() {
            requested = false
            network = null
            ready = false
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread({ loop() }, "signal-wifi").also { it.start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        worker?.interrupt()
        worker?.join(800)
        worker = null
        releaseRequest()
        network = null
        ready = false
        jobs.clear()
    }

    fun requestVehicles() {
        jobs.add("GET /api/vehicles")
    }

    fun selectVehicle(id: String) {
        jobs.add("POST /api/vehicle?id=$id")
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        while (running.get()) {
            val link = network ?: findNetwork()
            if (link == null) {
                ready = false
                listener.onWaiting(app.getString(R.string.status_wifi_waiting))
                sleep(1_000)
                continue
            }
            if (!ready) {
                ready = true
                misses = 0
                listener.onReady()
                jobs.add("GET /api/vehicles")
            }
            try {
                listener.onState(http(link, "GET", "/api/state"))
                misses = 0
            } catch (error: Exception) {
                if (!running.get()) return
                misses += 1
                Log.w(TAG, "Wi-Fi state", error)
                if (misses >= 3) {
                    ready = false
                    network = null
                    listener.onWaiting(app.getString(R.string.status_wifi_lost))
                }
            }
            drain(link)
            sleep(300)
        }
    }

    private fun drain(link: Network) {
        while (true) {
            val job = jobs.poll() ?: return
            val method = job.substringBefore(' ')
            val path = job.substringAfter(' ')
            try {
                listener.onText(http(link, method, path))
            } catch (error: Exception) {
                Log.w(TAG, job, error)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun findNetwork(): Network? {
        val current = network
        if (current != null && probe(current)) return current
        for (candidate in connectivity.allNetworks) {
            val caps = connectivity.getNetworkCapabilities(candidate) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (probe(candidate)) {
                network = candidate
                return candidate
            }
        }
        if (requested && SystemClock.elapsedRealtime() >= nextRequestAt) releaseRequest()
        requestBoard()
        return null
    }

    @SuppressLint("MissingPermission")
    private fun requestBoard() {
        if (requested || SystemClock.elapsedRealtime() < nextRequestAt) return
        val specifier = WifiNetworkSpecifier.Builder()
            .setSsidPattern(PatternMatcher(AP_PREFIX, PatternMatcher.PATTERN_PREFIX))
            .setWpa2Passphrase(AP_PASSWORD)
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        try {
            connectivity.requestNetwork(request, callback)
            requested = true
            nextRequestAt = SystemClock.elapsedRealtime() + 8_000
        } catch (error: Exception) {
            Log.w(TAG, "requestNetwork", error)
        }
    }

    private fun releaseRequest() {
        if (!requested) return
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        requested = false
    }

    private fun probe(candidate: Network): Boolean {
        return try {
            http(candidate, "GET", "/api/state", 400)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun http(link: Network, method: String, path: String, timeoutMs: Int = 2_000): String {
        val connection = link.openConnection(URL("http://$AP_HOST$path")) as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.instanceFollowRedirects = false
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("HTTP $code")
            return body
        } finally {
            connection.disconnect()
        }
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val TAG = "Signal"
        private const val AP_PREFIX = "Signal"
        private const val AP_PASSWORD = "signal123"
        private const val AP_HOST = "192.168.4.1"
    }
}
