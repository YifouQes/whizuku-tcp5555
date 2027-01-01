package moe.shizuku.manager.adb

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.lifecycle.Observer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.EnvironmentUtils
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Shevery-style TCP 5555 support, isolated from Whizuku's normal
 * Wireless-debugging routing.
 *
 * Binding deliberately uses the same [AdbMdns] discovery and [AdbClient]
 * handshake implementation that Whizuku already uses for a working original
 * Wireless debugging start. [AdbClient] only gained a generic `command`
 * method so this TCP-only controller can send `tcpip:5555` over that same
 * proven transport. No custom ADB handshake client or filtered mDNS resolver
 * is involved in binding anymore.
 *
 * Callers route through [TcpRoutePolicy]: TCP is used only when the preference
 * is enabled and the authenticated 5555 endpoint is ready; otherwise the
 * original Whizuku path runs unchanged.
 */
object TcpModeController {
    private const val TAG = "TcpModeController"
    private const val KEY_NAME = "shizuku"
    private const val FAST_PORT_PROBE_MS = 250
    private const val READY_CHECK_ATTEMPTS = 20
    private const val READY_CHECK_DELAY_MS = 250L
    private const val MDNS_TIMEOUT_MS = 20_000L
    private const val TCP_START_ATTEMPTS = 5
    private const val TCP_START_DELAY_MS = 400L
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 15_000
    private val bindMutex = Mutex()

    /** Cheap raw loopback check. UI calls this only from an IO dispatcher. */
    fun isPortOpen(port: Int = TcpMode.DEFAULT_PORT, host: String = TcpMode.HOST): Boolean {
        if (!TcpMode.isValidPort(port)) return false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), FAST_PORT_PROBE_MS)
                true
            }
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    /**
     * True only when port 5555 accepts an authenticated ADB handshake with
     * Whizuku's stored key. This uses the original Whizuku [AdbClient] that is
     * already proven to work with the paired watch. Always call off the main
     * thread.
     */
    fun isAdbEndpointReady(port: Int = TcpMode.DEFAULT_PORT): Boolean {
        val key = try {
            loadKey()
        } catch (e: Throwable) {
            Log.w(TAG, "Unable to load ADB key for endpoint probe", e)
            return false
        }
        return isAdbEndpointReady(port, key)
    }

    /** Same check as [isAdbEndpointReady], reusing an already loaded key. */
    fun isAdbEndpointReady(port: Int = TcpMode.DEFAULT_PORT, key: AdbKey): Boolean {
        if (!TcpMode.isValidPort(port)) return false
        return try {
            newClient(port, key).use { it.connect() }
            true
        } catch (e: Throwable) {
            Log.d(TAG, "ADB probe failed for port $port: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /**
     * Central routing decision for callers that already hold an ADB key.
     * Never returns true when the preference is off or 5555 is not actually
     * serving ADB, so those cases are guaranteed to use Whizuku's original
     * pairing, Wireless-debugging discovery and starter logic.
     */
    fun shouldUseTcp5555(key: AdbKey): Boolean {
        if (!ShizukuSettings.isTcpModeEnabled()) return false
        return isAdbEndpointReady(TcpMode.DEFAULT_PORT, key)
    }

    /** Convenience for UI/receiver code that does not have a key yet. */
    fun shouldUseTcp5555(): Boolean {
        if (!ShizukuSettings.isTcpModeEnabled()) return false
        return isAdbEndpointReady(TcpMode.DEFAULT_PORT)
    }

    /**
     * Runs Whizuku's regular internal starter command over the already
     * verified plain TCP 5555 endpoint using the original ADB transport.
     * Retries only while establishing the session. Once the shell command's
     * A_OPEN has been written it is never re-sent, because the native starter
     * replaces a previous server process and a duplicate launch is harmful.
     *
     * @throws Exception if no attempt was accepted by adbd.
     */
    suspend fun startShizukuOverTcp(
        key: AdbKey,
        onOutput: (String) -> Unit = {},
    ) {
        var lastFailure: Throwable? = null
        for (attempt in 0 until TCP_START_ATTEMPTS) {
            var dispatched = false
            try {
                newClient(TcpMode.DEFAULT_PORT, key).use { client ->
                    client.connect()
                    client.shellCommand(
                        command = Starter.internalCommand,
                        listener = { bytes -> onOutput(String(bytes)) },
                        onDispatched = { dispatched = true },
                    )
                }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (dispatched) throw e
                lastFailure = e
                Log.w(TAG, "TCP 5555 starter attempt ${attempt + 1} failed: ${e.message}")
                if (attempt < TCP_START_ATTEMPTS - 1) {
                    delay(TCP_START_DELAY_MS * (attempt + 1))
                }
            }
        }
        throw lastFailure ?: IllegalStateException("Unable to start service over TCP 5555")
    }

    /**
     * One-shot "Bind ADB to 5555" attempt used by the TCP screen and by the
     * background auto-bind after a successful original ADB start. Starts by
     * checking whether the target already answers with our key; only when it
     * does not does this find a source using the same original discovery and
     * client paths that a normal Whizuku Wireless ADB start uses.
     */
    suspend fun ensureBound(
        context: Context,
        onLog: (String) -> Unit = {},
    ): TcpBindResult = bindMutex.withLock {
        currentCoroutineContext().ensureActive()
        if (!ShizukuSettings.isTcpModeEnabled()) {
            return@withLock TcpBindResult.Failed(TcpBindFailure.MODE_DISABLED)
        }
        val key = try {
            loadKey()
        } catch (e: Throwable) {
            Log.w(TAG, "Unable to prepare ADB key", e)
            return@withLock TcpBindResult.Failed(TcpBindFailure.KEY_UNAVAILABLE, e)
        }

        preflightTarget(key)?.let { return@withLock it }

        val sourcePort = findSourcePort(context, key, onLog)
            ?: return@withLock TcpBindResult.Failed(TcpBindFailure.NO_ADB_SOURCE)
        // Discovery can wait for mDNS. The user may have turned the mode off
        // (or this coroutine may have been cancelled) meanwhile; re-check
        // immediately before touching adbd.
        currentCoroutineContext().ensureActive()
        if (!ShizukuSettings.isTcpModeEnabled()) {
            return@withLock TcpBindResult.Failed(TcpBindFailure.MODE_DISABLED)
        }
        onLog("Switching ADB from local port $sourcePort to ${TcpMode.DEFAULT_PORT}")
        bindFromSourceLocked(sourcePort, key, onLog)
    }

    /**
     * Switches from a source port that has already been authenticated by
     * [findSourcePort] or by a receiver helper.
     */
    suspend fun bindFromSource(
        sourcePort: Int,
        key: AdbKey,
        onLog: (String) -> Unit = {},
    ): TcpBindResult = bindMutex.withLock {
        currentCoroutineContext().ensureActive()
        if (!ShizukuSettings.isTcpModeEnabled()) {
            return@withLock TcpBindResult.Failed(TcpBindFailure.MODE_DISABLED)
        }
        bindFromSourceLocked(sourcePort, key, onLog)
    }

    private suspend fun bindFromSourceLocked(
        sourcePort: Int,
        key: AdbKey,
        onLog: (String) -> Unit,
    ): TcpBindResult {
        preflightTarget(key)?.let { return it }

        val coordinator = TcpBindCoordinator(
            port = TcpMode.DEFAULT_PORT,
            probeAdb = { port -> isPortOpen(port) },
            sendTcpip = { source, target -> sendTcpip(source, target, key, onLog) },
        )
        val result = coordinator.bind(sourcePort)
        if (result !is TcpBindResult.Bound) return result
        currentCoroutineContext().ensureActive()
        if (!ShizukuSettings.isTcpModeEnabled()) {
            return TcpBindResult.Failed(TcpBindFailure.MODE_DISABLED)
        }

        // A listener on 5555 is not enough: confirm that adbd actually
        // accepts our ADB key before reporting success to the UI. This also
        // covers the coordinator's alreadyBound fast path.
        val ready = awaitAdbReady(TcpMode.DEFAULT_PORT, key, READY_CHECK_ATTEMPTS)
        return if (ready && ShizukuSettings.isTcpModeEnabled()) {
            onLog("ADB is ready on TCP port ${TcpMode.DEFAULT_PORT}")
            result
        } else {
            TcpBindResult.Failed(
                if (!ShizukuSettings.isTcpModeEnabled()) TcpBindFailure.MODE_DISABLED
                else TcpBindFailure.TARGET_NOT_READY
            )
        }
    }

    private suspend fun preflightTarget(key: AdbKey): TcpBindResult? {
        if (!isPortOpen(TcpMode.DEFAULT_PORT)) return null
        return if (awaitAdbReady(TcpMode.DEFAULT_PORT, key, 2)) {
            TcpBindResult.Bound(TcpMode.DEFAULT_PORT, alreadyBound = true)
        } else {
            // Something is listening on 5555 but it does not accept our key.
            // Do not send tcpip to the source.
            TcpBindResult.Failed(TcpBindFailure.PORT_IN_USE)
        }
    }

    @Synchronized
    private fun loadKey(): AdbKey =
        AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), KEY_NAME)

    private fun newClient(port: Int, key: AdbKey): AdbClient =
        AdbClient(
            host = TcpMode.HOST,
            port = port,
            key = key,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
        )

    private fun sendTcpip(
        sourcePort: Int,
        targetPort: Int,
        key: AdbKey,
        onLog: (String) -> Unit,
    ) {
        if (!ShizukuSettings.isTcpModeEnabled()) {
            throw CancellationException("TCP 5555 mode was disabled before tcpip was sent")
        }
        newClient(sourcePort, key).use { client ->
            client.connect()
            if (!ShizukuSettings.isTcpModeEnabled()) {
                throw CancellationException("TCP 5555 mode was disabled before tcpip was sent")
            }
            onLog("Sending tcpip:$targetPort to local ADB on port $sourcePort")
            client.command("tcpip:$targetPort") { bytes ->
                val reply = String(bytes).trim()
                if (reply.isNotEmpty()) onLog("ADB: $reply")
            }
        }
    }

    /**
     * Candidates come only from local ADB hints and the original proven
     * Whizuku mDNS callback: the last successfully used port (recorded after
     * a real original ADB start), the current system ADB port, and Android
     * 11+ `_adb-tls-connect._tcp` discovery via [AdbMdns]. Every candidate is
     * authenticated with the original [AdbClient] and our key before
     * `tcpip` is sent.
     */
    private suspend fun findSourcePort(
        context: Context,
        key: AdbKey,
        onLog: (String) -> Unit,
    ): Int? {
        val candidates = TcpMode.sourcePortCandidates(
            lastPort = ShizukuSettings.getLastAdbPort(),
            systemPort = EnvironmentUtils.getAdbTcpPort(),
        )
        for (candidate in candidates) {
            if (!isPortOpen(candidate)) continue
            if (awaitAdbReady(candidate, key, 2)) {
                ShizukuSettings.setLastAdbPort(candidate)
                onLog("Found authenticated local ADB on port $candidate")
                return candidate
            }
            onLog("Port $candidate is open but did not complete the ADB handshake")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            repeat(2) { round ->
                val mdnsPort = discoverWirelessDebuggingPort(context, key, onLog)
                if (mdnsPort != null && mdnsPort != TcpMode.DEFAULT_PORT) {
                    ShizukuSettings.setLastAdbPort(mdnsPort)
                    onLog("Found authenticated Wireless debugging port $mdnsPort")
                    return mdnsPort
                }
                if (round == 0) {
                    onLog("No authenticated Wireless debugging source yet; retrying original mDNS discovery")
                }
            }
        }
        return null
    }

    private suspend fun awaitAdbReady(
        port: Int,
        key: AdbKey,
        attempts: Int,
    ): Boolean {
        repeat(attempts) { attempt ->
            if (isAdbEndpointReady(port, key)) return true
            if (attempt < attempts - 1) delay(READY_CHECK_DELAY_MS)
        }
        return false
    }

    /**
     * TCP-only source discovery using Whizuku's original [AdbMdns] verbatim.
     * Its callback is the same one the working normal Wireless debugging path
     * consumes. Unlike that original consumer, this collector does not stop at
     * the first announcement: it keeps listening while each candidate is
     * verified with a real original-[AdbClient] handshake on loopback, so a
     * LAN device's announcement cannot mask the watch endpoint.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun discoverWirelessDebuggingPort(
        context: Context,
        key: AdbKey,
        onLog: (String) -> Unit,
    ): Int? = withContext(Dispatchers.Main.immediate) {
        val ports = Channel<Int>(Channel.UNLIMITED)
        var discovery: AdbMdns? = null
        try {
            discovery = AdbMdns(
                context.applicationContext,
                AdbMdns.TLS_CONNECT,
                Observer<Int> { port ->
                    if (port in 1..65535 && port != TcpMode.DEFAULT_PORT) {
                        ports.trySend(port)
                    }
                },
            ).also { it.start() }
            withTimeoutOrNull(MDNS_TIMEOUT_MS) {
                val checked = HashSet<Int>()
                for (port in ports) {
                    if (!checked.add(port)) continue
                    onLog("Wireless debugging candidate discovered: $port")
                    // This runs on IO while the original NSD listener remains
                    // active on Main; further resolved ports are buffered.
                    val authenticated = withContext(Dispatchers.IO) {
                        isPortOpen(port) && awaitAdbReady(port, key, 2)
                    }
                    if (authenticated) {
                        return@withTimeoutOrNull port
                    }
                    onLog("Port $port did not authenticate as local ADB")
                }
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "mDNS source discovery failed", e)
            onLog("Wireless debugging discovery failed: ${e.message ?: e.javaClass.simpleName}")
            null
        } finally {
            runCatching { discovery?.stop() }
            ports.close()
        }
    }
}
