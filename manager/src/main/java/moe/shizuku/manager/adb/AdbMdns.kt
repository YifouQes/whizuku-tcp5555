package moe.shizuku.manager.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.lifecycle.Observer
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Discovers local ADB TLS endpoints.
 *
 * Android's NSD implementation permits only one active resolve at a time.
 * Resolutions are therefore serialized and de-duplicated: a watch on a network
 * with several `_adb-tls-connect._tcp` services can still resolve its own port
 * instead of failing with `FAILURE_ALREADY_ACTIVE`, and duplicate
 * announcements are ignored. The lifecycle state is synchronized so stopping
 * discovery before `onDiscoveryStarted` cannot leave the listener registered.
 */
@RequiresApi(Build.VERSION_CODES.R)
class AdbMdns(
    context: Context, private val serviceType: String,
    private val observer: Observer<Int>
) {

    private val lock = Any()
    private var registered = false
    @Volatile
    private var running = false
    private var serviceName: String? = null
    private var resolving = false
    private var resolvingName: String? = null
    private var generation = 0
    private val pendingResolutions = ArrayDeque<NsdServiceInfo>()
    private val listener = DiscoveryListener(this)
    private val nsdManager: NsdManager = context.getSystemService(NsdManager::class.java)

    fun start() {
        synchronized(lock) {
            if (running) return
            running = true
            if (!registered) {
                try {
                    nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                } catch (e: Throwable) {
                    running = false
                    Log.w(TAG, "Failed to start discovery for $serviceType", e)
                }
            }
        }
    }

    fun stop() {
        val shouldStop = synchronized(lock) {
            if (!running) return
            running = false
            pendingResolutions.clear()
            // NsdManager may not deliver a callback for a resolve cancelled by
            // stopServiceDiscovery, so do not leave the queue wedged across a
            // stop/start cycle (HomeViewModel restarts discovery as a heartbeat).
            resolving = false
            resolvingName = null
            generation++
            registered
        }
        if (shouldStop) {
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to stop discovery for $serviceType", e)
            }
        }
    }

    private fun onDiscoveryStart() {
        val stopImmediately = synchronized(lock) {
            if (running) {
                registered = true
                false
            } else {
                registered = false
                true
            }
        }
        // stop() was called before onDiscoveryStarted: no discovery was
        // registered yet, so stop it as soon as Android reports it started.
        if (stopImmediately) {
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to stop late-started discovery for $serviceType", e)
            }
        }
    }

    private fun onDiscoveryStartFailed() {
        synchronized(lock) {
            registered = false
            running = false
            resolving = false
            pendingResolutions.clear()
            resolvingName = null
            generation++
        }
    }

    private fun onDiscoveryStop() {
        synchronized(lock) {
            registered = false
        }
    }

    private fun onServiceFound(info: NsdServiceInfo) {
        val name = info.serviceName ?: ""
        val toResolve = synchronized(lock) {
            if (!running) return
            if (resolvingName == name || pendingResolutions.any { (it.serviceName ?: "") == name }) return
            if (resolving) {
                pendingResolutions.addLast(info)
                null
            } else {
                resolving = true
                resolvingName = name
                info
            }
        } ?: return
        resolve(toResolve)
    }

    private fun resolve(info: NsdServiceInfo) {
        val resolveGeneration = synchronized(lock) { generation }
        try {
            nsdManager.resolveService(info, ResolveListener(this, resolveGeneration))
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to resolve ${info.serviceName}", e)
            finishResolve(resolveGeneration)
        }
    }

    private fun finishResolve(resolveGeneration: Int) {
        val next = synchronized(lock) {
            if (resolveGeneration != generation) return
            if (!running) {
                resolving = false
                resolvingName = null
                pendingResolutions.clear()
                null
            } else {
                val nextInfo = pendingResolutions.removeFirstOrNull()
                resolving = nextInfo != null
                resolvingName = nextInfo?.serviceName
                nextInfo
            }
        } ?: return
        resolve(next)
    }

    private fun onServiceLost(info: NsdServiceInfo) {
        if (info.serviceName == serviceName) {
            serviceName = null
            observer.onChanged(-1)
        }
    }

    private fun onServiceResolved(resolvedService: NsdServiceInfo, resolveGeneration: Int) {
        if (synchronized(lock) { resolveGeneration != generation }) return
        var resolvedPort = -1
        try {
            if (running) {
                val host = resolvedService.host?.hostAddress
                val port = resolvedService.port

                // Check if the port is reachable before notifying.
                if (host != null && isPortReachable(host, port)) {
                    serviceName = resolvedService.serviceName
                    resolvedPort = port
                } else {
                    Log.d(TAG, "Resolved service ${resolvedService.serviceName} at $host:$port is not reachable")
                }
            }
        } finally {
            finishResolve(resolveGeneration)
        }
        if (resolvedPort > 0) {
            observer.onChanged(resolvedPort)
        }
    }

    private fun onResolveFailed(resolveGeneration: Int) {
        finishResolve(resolveGeneration)
    }

    private fun isPortReachable(host: String, port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 2000)
            true
        }
    } catch (e: Exception) {
        false
    }


    internal class DiscoveryListener(private val adbMdns: AdbMdns) : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {
            Log.v(TAG, "onDiscoveryStarted: $serviceType")

            adbMdns.onDiscoveryStart()
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.v(TAG, "onStartDiscoveryFailed: $serviceType, $errorCode")
            adbMdns.onDiscoveryStartFailed()
        }

        override fun onDiscoveryStopped(serviceType: String) {
            Log.v(TAG, "onDiscoveryStopped: $serviceType")

            adbMdns.onDiscoveryStop()
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.v(TAG, "onStopDiscoveryFailed: $serviceType, $errorCode")
            adbMdns.onDiscoveryStop()
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "onServiceFound: ${serviceInfo.serviceName}")

            adbMdns.onServiceFound(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "onServiceLost: ${serviceInfo.serviceName}")

            adbMdns.onServiceLost(serviceInfo)
        }
    }

    internal class ResolveListener(
        private val adbMdns: AdbMdns,
        private val generation: Int,
    ) : NsdManager.ResolveListener {
        override fun onResolveFailed(nsdServiceInfo: NsdServiceInfo, i: Int) {
            adbMdns.onResolveFailed(generation)
        }

        override fun onServiceResolved(nsdServiceInfo: NsdServiceInfo) {
            adbMdns.onServiceResolved(nsdServiceInfo, generation)
        }

    }

    companion object {
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        const val TAG = "AdbMdns"
    }
}
