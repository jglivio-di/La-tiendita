package com.thehub.reader.model

/**
 * Patrón State (GoF Cap. 5):
 * Encapsula el comportamiento y las transiciones válidas entre modos de lectura
 * (`Guided`, `AutoPlay`, `FreePinchPaused`), evitando dispersar banderas auxiliares
 * (`resumeToAutoPlaySpeed`) y condicionales `when (mode)` en el ViewModel.
 */
sealed interface ReaderModeState {
    val uiMode: ReaderMode

    fun onStepChanged(): ReaderModeState = this
    fun onToggleAutoPlay(defaultSpeed: AutoPlaySpeed): ReaderModeState
    fun onCycleAutoPlaySpeed(): ReaderModeState = this
    fun onAutoPlayTick(remainingMs: Long, progress: Float): ReaderModeState = this
    fun onPinchPause(transform: ManualCameraTransform): ReaderModeState =
        FreePinchPausedState(transform = transform, previousState = this)
    fun onResumeFromPinch(): ReaderModeState = this
    fun onEndOfComicReached(): ReaderModeState = this
    fun onSettingsSpeedChanged(newDefaultSpeed: AutoPlaySpeed): ReaderModeState = this

    data object GuidedState : ReaderModeState {
        override val uiMode: ReaderMode = ReaderMode.Guided

        override fun onToggleAutoPlay(defaultSpeed: AutoPlaySpeed): ReaderModeState =
            AutoPlayState(speed = defaultSpeed)
    }

    data class AutoPlayState(
        val speed: AutoPlaySpeed = AutoPlaySpeed.NORMAL,
        val progress: Float = 0f,
        val remainingMillis: Long = 0L
    ) : ReaderModeState {
        override val uiMode: ReaderMode = ReaderMode.AutoPlay(
            speed = speed,
            progress = progress,
            remainingMillis = remainingMillis
        )

        override fun onStepChanged(): ReaderModeState =
            copy(progress = 0f, remainingMillis = 0L)

        override fun onToggleAutoPlay(defaultSpeed: AutoPlaySpeed): ReaderModeState =
            GuidedState

        override fun onCycleAutoPlaySpeed(): ReaderModeState =
            copy(speed = speed.next(), progress = 0f)

        override fun onAutoPlayTick(remainingMs: Long, progress: Float): ReaderModeState =
            copy(remainingMillis = remainingMs, progress = progress)

        override fun onEndOfComicReached(): ReaderModeState =
            GuidedState

        override fun onSettingsSpeedChanged(newDefaultSpeed: AutoPlaySpeed): ReaderModeState =
            if (speed != newDefaultSpeed) copy(speed = newDefaultSpeed) else this
    }

    data class FreePinchPausedState(
        val transform: ManualCameraTransform,
        val previousState: ReaderModeState
    ) : ReaderModeState {
        override val uiMode: ReaderMode = ReaderMode.FreePinchPaused(transform)

        override fun onToggleAutoPlay(defaultSpeed: AutoPlaySpeed): ReaderModeState {
            val resumeSpeed = (previousState as? AutoPlayState)?.speed ?: defaultSpeed
            return AutoPlayState(speed = resumeSpeed)
        }

        override fun onPinchPause(transform: ManualCameraTransform): ReaderModeState =
            copy(transform = transform)

        override fun onResumeFromPinch(): ReaderModeState =
            when (previousState) {
                is AutoPlayState -> previousState.copy(progress = 0f, remainingMillis = 0L)
                else -> GuidedState
            }
    }
}
