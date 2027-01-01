package moe.shizuku.manager.adb

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import moe.shizuku.manager.ShizukuSettings

/**
 * Automatic TCP 5555 binding after a normal (original) Wireless debugging
 * start has actually connected and produced a binder.
 *
 * This only changes the local adbd port. It deliberately never launches the
 * service through 5555: the user starts it later from the normal "Start via
 * Wireless debugging" action (which works offline once 5555 is bound).
 */
object TcpAutoBind {
    private const val TAG = "TcpAutoBind"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun afterOriginalAdbConnected(sourcePort: Int, key: AdbKey) {
        if (sourcePort == TcpMode.DEFAULT_PORT || !ShizukuSettings.isTcpModeEnabled()) return
        scope.launch {
            try {
                // Re-check both facts just before changing adbd: the mode may
                // have been turned off, or another path may already be bound.
                if (!ShizukuSettings.isTcpModeEnabled()) return@launch
                if (TcpModeController.isAdbEndpointReady(TcpMode.DEFAULT_PORT, key)) return@launch
                val result = TcpModeController.bindFromSource(sourcePort, key) { line ->
                    Log.d(TAG, line)
                }
                when (result) {
                    is TcpBindResult.Bound ->
                        Log.i(TAG, "Wireless debugging port $sourcePort was automatically bound to TCP 5555")
                    is TcpBindResult.Failed ->
                        Log.w(TAG, "Automatic bind to TCP 5555 failed: ${result.reason}", result.cause)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Automatic bind to TCP 5555 failed", e)
            }
        }
    }
}
