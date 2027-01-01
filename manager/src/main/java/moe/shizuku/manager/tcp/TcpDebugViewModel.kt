package moe.shizuku.manager.tcp

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.TcpBindFailure
import moe.shizuku.manager.adb.TcpBindResult
import moe.shizuku.manager.adb.TcpMode
import moe.shizuku.manager.adb.TcpModeController
import rikka.shizuku.Shizuku

enum class TcpNotice {
    BOUND,
    ALREADY_BOUND,
    NO_ADB_SOURCE,
    BIND_FAILED,
    KEY_UNAVAILABLE,
}

data class TcpDebugUiState(
    val enabled: Boolean = false,
    val port: Int = TcpMode.DEFAULT_PORT,
    val portOpen: Boolean = false,
    val serviceRunning: Boolean = false,
    val serviceUid: Int? = null,
    val busy: Boolean = false,
    val notice: TcpNotice? = null,
)

private data class TcpInspection(
    val enabled: Boolean,
    val portOpen: Boolean,
    val serviceRunning: Boolean,
    val serviceUid: Int?,
)

/**
 * Owns the Wear-friendly TCP 5555 screen state. Network work stays off the
 * main thread and is refreshed on screen entry, after actions, or on demand
 * instead of running a periodic polling loop.
 */
class TcpDebugViewModel(application: Application) : AndroidViewModel(application) {
    private val tag = "TcpDebugViewModel"
    private val _state = MutableStateFlow(
        TcpDebugUiState(enabled = ShizukuSettings.isTcpModeEnabled())
    )
    val state: StateFlow<TcpDebugUiState> = _state.asStateFlow()

    private var bindingJob: Job? = null
    private var refreshJob: Job? = null

    /**
     * Refresh once when the screen becomes visible. A continuous two-second
     * binder/socket poll caused visible stutter on low-power Wear devices and
     * is unnecessary: state is also refreshed after the switch changes and
     * when the user taps the status card.
     */
    fun startMonitoring() {
        if (bindingJob?.isActive == true) return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            // Inspect first so opening an already-bound page does not flash
            // the "binding" state or make a needless switch attempt.
            val inspection = inspect()
            currentCoroutineContext().ensureActive()
            publishInspection(inspection)
            if (inspection.enabled && !inspection.portOpen) {
                // No manual bind button: opening the page while enabled and
                // unbound makes one automatic attempt (for example after a
                // reboot or a start path that has not bound yet).
                startBinding(cancelRefresh = false)
            }
        }
    }

    /** Retained for the Activity lifecycle API; no background poll to stop. */
    fun stopMonitoring() = Unit

    fun refresh() {
        // A bind owns the state until it settles. Ignoring a refresh tap
        // during that window prevents a pre-bind probe from overwriting the
        // newer bound state.
        if (bindingJob?.isActive == true) return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            publishInspection(inspect())
        }
    }

    private suspend fun inspect(): TcpInspection {
        val enabled = ShizukuSettings.isTcpModeEnabled()
        // A raw listener on 5555 is not enough: the UI reports "bound" only
        // when adbd accepts our key there (and routing uses the same test).
        val portOpen = TcpModeController.isAdbEndpointReady()
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val uid = if (running) {
            runCatching { Shizuku.getUid() }.getOrNull()
        } else {
            null
        }
        // A newer refresh or leaving the page may have cancelled this job.
        // Never let an older slow ADB probe overwrite fresher UI state.
        currentCoroutineContext().ensureActive()
        return TcpInspection(enabled, portOpen, running, uid)
    }

    private fun publishInspection(inspection: TcpInspection) {
        _state.update {
            it.copy(
                enabled = inspection.enabled,
                portOpen = inspection.portOpen,
                serviceRunning = inspection.serviceRunning,
                serviceUid = inspection.serviceUid,
            )
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (enabled) {
            ShizukuSettings.setTcpModeEnabled(true)
            _state.update {
                it.copy(enabled = true, notice = null)
            }
            // Bind automatically when possible, but never launch the service
            // through 5555 here. The user starts it from the normal wireless
            // action (which can run offline once 5555 is bound).
            startBinding()
        } else {
            bindingJob?.cancel()
            bindingJob = null
            ShizukuSettings.setTcpModeEnabled(false)
            _state.update {
                it.copy(
                    enabled = false,
                    busy = false,
                    notice = null,
                )
            }
            refresh()
        }
    }

    private fun startBinding(cancelRefresh: Boolean = true) {
        if (bindingJob?.isActive == true) return
        if (cancelRefresh) {
            refreshJob?.cancel()
            refreshJob = null
        }
        _state.update {
            it.copy(busy = true, notice = null)
        }
        bindingJob = viewModelScope.launch(Dispatchers.IO) {
            val result = TcpModeController.ensureBound(getApplication()) { line ->
                Log.d(tag, line)
            }
            // Turning the mode off cancels this job while the blocking ADB
            // operation is already in flight; do not publish a success notice
            // for that cancellation.
            currentCoroutineContext().ensureActive()

            when (result) {
                is TcpBindResult.Bound -> {
                    val inspection = inspect()
                    _state.update {
                        it.copy(
                            enabled = inspection.enabled,
                            portOpen = inspection.portOpen,
                            serviceRunning = inspection.serviceRunning,
                            serviceUid = inspection.serviceUid,
                            busy = false,
                            notice = if (!inspection.portOpen) {
                                TcpNotice.BIND_FAILED
                            } else if (result.alreadyBound) {
                                TcpNotice.ALREADY_BOUND
                            } else {
                                TcpNotice.BOUND
                            },
                        )
                    }
                }

                is TcpBindResult.Failed -> {
                    val notice = when (result.reason) {
                        TcpBindFailure.NO_ADB_SOURCE -> TcpNotice.NO_ADB_SOURCE
                        TcpBindFailure.KEY_UNAVAILABLE -> TcpNotice.KEY_UNAVAILABLE
                        else -> TcpNotice.BIND_FAILED
                    }
                    Log.w(tag, "TCP 5555 bind failed: ${result.reason}", result.cause)
                    _state.update {
                        it.copy(busy = false, notice = notice)
                    }
                    publishInspection(inspect())
                }
            }
        }
    }

    override fun onCleared() {
        bindingJob?.cancel()
        refreshJob?.cancel()
        refreshJob = null
        super.onCleared()
    }
}
