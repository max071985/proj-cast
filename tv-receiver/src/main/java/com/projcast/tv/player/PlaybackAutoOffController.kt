package com.projcast.tv.player

import com.projcast.tv.media.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class StreamStopReason(
    val label: String,
    val eligibleForAutoOff: Boolean
) {
    NATURAL_END("Stream ended", true),
    STREAM_OFFLINE("Stream went offline", true),
    STREAM_STALLED("Stream stalled", true),
    REMOTE_DISCONNECTED("Cast disconnected", true),
    CRASH_RECOVERED("Playback interrupted", true),
    USER_MANUAL("Stopped", false),
    INITIAL_LOAD_ERROR("Load failed", false)
}

data class AutoOffCountdownState(
    val remainingSeconds: Int = 0,
    val totalSeconds: Int = 0,
    val reason: String? = null,
    val error: String? = null,
    val isPoweringOff: Boolean = false
)

class PlaybackAutoOffController(
    private val scope: CoroutineScope,
    private val isEnabled: () -> Boolean,
    private val graceSecondsProvider: () -> Int,
    private val isPowerControlReady: () -> Boolean,
    private val onTriggerShutdown: () -> Unit,
    private val waitOneSecond: suspend () -> Unit = { delay(1_000L) }
) {
    private val _state = MutableStateFlow(AutoOffCountdownState())
    val state: StateFlow<AutoOffCountdownState> = _state.asStateFlow()

    var hadActivePlayback: Boolean = false
        private set

    private var countdownJob: Job? = null

    fun resetSession() {
        cancel()
        hadActivePlayback = false
    }

    fun markActivePlayback() {
        hadActivePlayback = true
        if (countdownJob?.isActive == true || _state.value.remainingSeconds > 0 || _state.value.error != null) {
            cancel()
        }
    }

    fun onStreamStopped(reason: StreamStopReason) {
        val wasPlaying = hadActivePlayback
        hadActivePlayback = false

        if (!reason.eligibleForAutoOff || !wasPlaying) {
            cancel()
            return
        }
        if (!isEnabled()) {
            cancel()
            return
        }
        if (!isPowerControlReady()) {
            countdownJob?.cancel()
            countdownJob = null
            _state.value = AutoOffCountdownState(
                error = SETUP_REQUIRED_MESSAGE
            )
            return
        }

        countdownJob?.cancel()
        val total = AppPrefs.normalizeAutoOffGraceSeconds(graceSecondsProvider())
        val job = scope.launch(start = CoroutineStart.LAZY) {
            for (sec in total downTo 1) {
                if (!isEnabled()) {
                    _state.value = AutoOffCountdownState()
                    return@launch
                }
                if (!isPowerControlReady()) {
                    _state.value = AutoOffCountdownState(error = DISCONNECTED_MESSAGE)
                    return@launch
                }
                _state.value = AutoOffCountdownState(
                    remainingSeconds = sec,
                    totalSeconds = total,
                    reason = reason.label,
                    error = null
                )
                waitOneSecond()
            }

            if (!isEnabled()) {
                _state.value = AutoOffCountdownState()
                return@launch
            }
            if (!isPowerControlReady()) {
                _state.value = AutoOffCountdownState(error = DISCONNECTED_MESSAGE)
                return@launch
            }

            _state.value = AutoOffCountdownState(
                remainingSeconds = 0,
                totalSeconds = 0,
                reason = POWERING_OFF_MESSAGE,
                error = null,
                isPoweringOff = true
            )
            countdownJob = null
            onTriggerShutdown()
        }
        countdownJob = job
        job.start()
    }

    fun cancel() {
        countdownJob?.cancel()
        countdownJob = null
        _state.value = AutoOffCountdownState()
    }

    fun onEnabledChanged(enabled: Boolean) {
        if (!enabled) {
            cancel()
        } else if (_state.value.error != null) {
            _state.value = _state.value.copy(error = null)
        }
    }

    fun onPowerControlReadyChanged(ready: Boolean) {
        if (ready) {
            if (_state.value.error != null) {
                _state.value = _state.value.copy(error = null)
            }
        } else if (_state.value.remainingSeconds > 0 || _state.value.isPoweringOff) {
            countdownJob?.cancel()
            countdownJob = null
            _state.value = AutoOffCountdownState(error = DISCONNECTED_MESSAGE)
        }
    }

    fun reportShutdownFailure(message: String) {
        countdownJob?.cancel()
        countdownJob = null
        _state.value = AutoOffCountdownState(error = message)
    }

    fun markPoweringOff() {
        countdownJob?.cancel()
        countdownJob = null
        _state.value = AutoOffCountdownState(
            reason = POWERING_OFF_MESSAGE,
            isPoweringOff = true
        )
    }

    companion object {
        const val SETUP_REQUIRED_MESSAGE =
            "Enable 'ProjCast Power Control' in TV Accessibility settings"
        const val DISCONNECTED_MESSAGE =
            "Auto-off canceled: Power Control service disconnected"
        const val POWERING_OFF_MESSAGE = "Powering off..."
    }
}
