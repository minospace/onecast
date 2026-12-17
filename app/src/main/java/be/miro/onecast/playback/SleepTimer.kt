package be.miro.onecast.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The sleep timer's state, shared by the player screen (which sets it and shows what's left) and
 * [PlaybackService] (which counts it down, fades out and pauses). A process-wide object rather than a
 * session command: the screen and the service always run in the same process, and the timer is
 * deliberately not persisted — a process death ends it, along with the playback it was timing.
 */
object SleepTimer {

    sealed interface Mode {
        /** Pause after [totalMs] of *playing* time; the countdown holds while paused. */
        data class Duration(val totalMs: Long) : Mode

        /** Pause when the current episode finishes, instead of moving on to Up Next. */
        data object EndOfEpisode : Mode

        /** Pause when [episodeId] reaches [positionMs] — the end of the chapter that was playing. */
        data class EndOfChapter(val episodeId: Long, val positionMs: Long) : Mode
    }

    /** [remainingMs] is what's left of a [Mode.Duration] countdown (unused by the other modes). */
    data class State(val mode: Mode, val remainingMs: Long)

    private val _state = MutableStateFlow<State?>(null)

    /** The running timer, or null when it's off. */
    val state: StateFlow<State?> = _state.asStateFlow()

    val isActive: Boolean get() = _state.value != null

    val stopsAtEpisodeEnd: Boolean get() = _state.value?.mode == Mode.EndOfEpisode

    fun start(mode: Mode) {
        _state.value = State(mode, (mode as? Mode.Duration)?.totalMs ?: 0L)
    }

    fun cancel() {
        _state.value = null
    }

    /** Starts a countdown over from its full length (shake to extend). False when nothing changed. */
    fun restart(): Boolean {
        val current = _state.value ?: return false
        val mode = current.mode as? Mode.Duration ?: return false
        _state.value = current.copy(remainingMs = mode.totalMs)
        return true
    }

    /** Counts a [Mode.Duration] down by [elapsedMs] of playing time; returns what's left. */
    internal fun countDown(elapsedMs: Long): Long {
        val current = _state.value ?: return 0L
        if (current.mode !is Mode.Duration) return 0L
        val left = (current.remainingMs - elapsedMs).coerceAtLeast(0L)
        _state.value = current.copy(remainingMs = left)
        return left
    }

    /** How long the volume takes to fade to nothing before the timer pauses playback. */
    const val FADE_MS = 10_000L
}
