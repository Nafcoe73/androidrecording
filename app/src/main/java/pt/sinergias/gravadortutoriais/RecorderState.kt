package pt.sinergias.gravadortutoriais

import android.net.Uri

enum class RecStatus { IDLE, COUNTDOWN, RECORDING, PAUSED }

/**
 * Estado partilhado entre o serviço de gravação e o ecrã principal.
 * Todas as chamadas são feitas na thread principal.
 */
object RecorderState {
    var status: RecStatus = RecStatus.IDLE
        private set
    var lastVideo: Uri? = null
        private set
    var lastError: String? = null
        private set

    private val listeners = mutableSetOf<() -> Unit>()

    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }

    fun update(
        status: RecStatus = this.status,
        lastVideo: Uri? = this.lastVideo,
        error: String? = null,
    ) {
        this.status = status
        this.lastVideo = lastVideo
        this.lastError = error
        listeners.toList().forEach { it() }
    }
}
