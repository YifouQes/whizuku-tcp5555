package moe.shizuku.manager.adb

import kotlinx.coroutines.delay

/**
 * Constants and small pure helpers for Whizuku's fixed-port local ADB mode.
 *
 * TCP mode always targets the well-known ADB port 5555. Keeping these helpers
 * free of Android dependencies makes the reconnection policy easy to unit test.
 */
object TcpMode {
    const val HOST = "127.0.0.1"
    const val DEFAULT_PORT = 5555

    fun isValidPort(port: Int): Boolean = port in 1..65535

    /**
     * Ports that may currently host the ADB daemon that should be switched to
     * TCP mode. The target port is deliberately excluded: it is handled by
     * [TcpBindCoordinator] as the destination, never as the command source.
     */
    fun sourcePortCandidates(lastPort: Int, systemPort: Int): List<Int> =
        sequenceOf(lastPort, systemPort)
            .filter { isValidPort(it) && it != DEFAULT_PORT }
            .distinct()
            .toList()
}

/**
 * The single routing rule between the new fixed-port mode and Whizuku's
 * original Wireless debugging flow.
 *
 * TCP 5555 may only take over when the user enabled it *and* a usable local
 * ADB endpoint is actually listening on 5555. Every other combination must
 * fall straight through to Whizuku's original pairing, mDNS discovery and
 * starter code without changing its target port.
 */
object TcpRoutePolicy {
    fun shouldUseTcp5555(tcpModeEnabled: Boolean, endpoint5555Ready: Boolean): Boolean {
        return tcpModeEnabled && endpoint5555Ready
    }

    fun targetPort(originalPort: Int, tcpModeEnabled: Boolean, endpoint5555Ready: Boolean): Int {
        return if (shouldUseTcp5555(tcpModeEnabled, endpoint5555Ready)) {
            TcpMode.DEFAULT_PORT
        } else {
            originalPort
        }
    }
}

enum class TcpBindFailure {
    MODE_DISABLED,
    NO_ADB_SOURCE,
    INVALID_SOURCE_PORT,
    TARGET_NOT_READY,
    PORT_IN_USE,
    KEY_UNAVAILABLE,
}

sealed interface TcpBindResult {
    data class Bound(val port: Int, val alreadyBound: Boolean = false) : TcpBindResult
    data class Failed(val reason: TcpBindFailure, val cause: Throwable? = null) : TcpBindResult
}

/**
 * Drives `tcpip:<port>` and waits for adbd to come back on the requested port.
 *
 * `adbd` commonly closes the old diagnostic socket before replying when it
 * restarts in TCP mode. A failed write is therefore not treated as a failure:
 * the target port is the source of truth. All effects are injected so the
 * timing and edge cases can be tested without a device.
 */
internal class TcpBindCoordinator(
    private val port: Int = TcpMode.DEFAULT_PORT,
    private val probeAdb: (Int) -> Boolean,
    private val sendTcpip: (sourcePort: Int, targetPort: Int) -> Unit,
    private val awaitRetry: suspend (Long) -> Unit = { delay(it) },
    // adbd may need several seconds to restart on slower Wear OS devices;
    // give it the same order of magnitude as Shevery's connect retry budget.
    private val maxAttempts: Int = 40,
    private val retryDelayMs: Long = 250L,
) {
    init {
        require(TcpMode.isValidPort(port)) { "Invalid target port: $port" }
        require(maxAttempts >= 1) { "maxAttempts must be positive" }
        require(retryDelayMs > 0) { "retryDelayMs must be positive" }
    }

    suspend fun bind(sourcePort: Int): TcpBindResult {
        if (probeAdb(port)) {
            return TcpBindResult.Bound(port, alreadyBound = true)
        }
        if (!TcpMode.isValidPort(sourcePort) || sourcePort == port) {
            return TcpBindResult.Failed(TcpBindFailure.INVALID_SOURCE_PORT)
        }

        var commandFailure: Throwable? = null
        try {
            sendTcpip(sourcePort, port)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Expected when adbd restarts and drops the old socket.
            commandFailure = e
        }

        repeat(maxAttempts) { attempt ->
            if (probeAdb(port)) {
                return TcpBindResult.Bound(port)
            }
            if (attempt < maxAttempts - 1) {
                awaitRetry(retryDelayMs)
            }
        }

        return TcpBindResult.Failed(TcpBindFailure.TARGET_NOT_READY, commandFailure)
    }
}
