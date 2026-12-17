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
import java.util.ArrayDeque

class WifiBoard(
    context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onWaiting()
        fun onReady()
        fun onState(json: String)
        fun onText(json: String)
    }

    private sealed class Job {
        data object Vehicles : Job()
        data class Select(val id: String) : Job()
    }

    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val jobs = ArrayDeque<Job>()
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            offered = network
        }

        override fun onLost(network: Network) {
            if (offered == network) offered = null
            if (active == network) active = null
        }
    }

    @Volatile private var running = false
    @Volatile private var offered: Network? = null
    @Volatile private var active: Network? = null
    private var worker: Thread? = null
    private var requested = false
    private var nextRequestAt = 0L
    private var misses = 0
    private var ready = false

    fun start() {
        if (running) return
        running = true
        worker = Thread({ loop() }, "signal-wifi").also { it.start() }
    }

    fun stop() {
        running = false
        worker?.interrupt()
        worker?.join(800)
        worker = null
        releaseRequest()
        offered = null
        active = null
        ready = false
        synchronized(jobs) { jobs.clear() }
    }

    fun requestVehicles() {
        offer(Job.Vehicles)
    }

    fun selectVehicle(id: String) {
        val trimmed = id.trim()
        if (trimmed.isEmpty()) return
        offer(Job.Select(trimmed))
    }

    private fun offer(job: Job) {
        synchronized(jobs) {
            if (job is Job.Vehicles && jobs.any { it is Job.Vehicles }) return
            jobs.addLast(job)
        }
    }

    private fun loop() {
        listener.onWaiting()
        while (running && !Thread.currentThread().isInterrupted) {
            val link = active ?: findNetwork()
            if (link == null) {
                noteDown()
                sleep(500)
                continue
            }
            try {
                val body = http(link, "GET", "/api/state", 2_000)
                misses = 0
                active = link
                if (!ready) {
                    ready = true
                    listener.onReady()
                }
                listener.onState(body)
                drain(link)
            } catch (_: Exception) {
                misses += 1
                if (misses >= 3) {
                    active = null
                    misses = 0
                    noteDown()
                }
            }
            sleep(300)
        }
    }

    private fun noteDown() {
        if (!ready) return
        ready = false
        listener.onWaiting()
    }

    @SuppressLint("MissingPermission")
    private fun findNetwork(): Network? {
        val manager = connectivity ?: return null
        val hinted = offered
        if (hinted != null && probe(hinted)) {
            active = hinted
            return hinted
        }
        for (candidate in manager.allNetworks) {
            val caps = manager.getNetworkCapabilities(candidate) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            if (probe(candidate)) {
                active = candidate
                return candidate
            }
        }
        if (requested && SystemClock.elapsedRealtime() >= nextRequestAt) releaseRequest()
        requestBoard()
        return null
    }

    @SuppressLint("MissingPermission")
    private fun requestBoard() {
        val manager = connectivity ?: return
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
            manager.requestNetwork(request, callback)
            requested = true
            nextRequestAt = SystemClock.elapsedRealtime() + 8_000
        } catch (error: Exception) {
            Log.w(TAG, "requestNetwork", error)
        }
    }

    private fun releaseRequest() {
        if (!requested) return
        try {
            connectivity?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        requested = false
    }

    private fun drain(link: Network) {
        val job = synchronized(jobs) { if (jobs.isEmpty()) null else jobs.removeFirst() } ?: return
        try {
            val body = when (job) {
                Job.Vehicles -> http(link, "GET", "/api/vehicles", 2_000)
                is Job.Select -> http(link, "POST", "/api/vehicle?id=${encode(job.id)}", 2_000)
            }
            listener.onText(body)
        } catch (error: Exception) {
            Log.w(TAG, "wifi job", error)
        }
    }

    private fun probe(candidate: Network): Boolean {
        return try {
            http(candidate, "GET", "/api/state", 400)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun http(link: Network, method: String, path: String, timeoutMs: Int): String {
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

    private fun encode(id: String): String {
        return java.net.URLEncoder.encode(id, Charsets.UTF_8.name())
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
