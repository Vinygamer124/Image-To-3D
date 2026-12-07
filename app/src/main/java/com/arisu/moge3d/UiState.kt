package com.arisu.moge3d

import kotlinx.coroutines.flow.MutableStateFlow

enum class Stage { IDLE, DOWNLOADING, LOADING, INFERRING, BUILDING, DONE, ERROR }

data class UiState(
    val stage: Stage = Stage.IDLE,
    val step: Int = 0,
    val title: String = "",
    val detail: String = "",
    val progress: Float = -1f      // -1 = không xác định, 0..1 = có %
) {
    val running: Boolean
        get() = stage == Stage.DOWNLOADING || stage == Stage.LOADING ||
                stage == Stage.INFERRING || stage == Stage.BUILDING
}

object AppState {
    val state = MutableStateFlow(UiState())
    @Volatile var mesh: Mesh? = null
}
