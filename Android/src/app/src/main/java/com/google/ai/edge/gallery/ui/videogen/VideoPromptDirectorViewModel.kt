package com.google.ai.edge.gallery.ui.videogen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.ai.edge.gallery.data.Model
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class VideoPromptDirectorUiState(
  val brief: String = "",
  val durationSeconds: Int = 6,
  val isPlanning: Boolean = false,
  val plan: VideoPromptPlan? = null,
  val error: String? = null,
)

@HiltViewModel
class VideoPromptDirectorViewModel @Inject constructor() : ViewModel() {
  private val planner = LocalVideoPromptPlanner()
  private val _uiState = MutableStateFlow(VideoPromptDirectorUiState())
  val uiState: StateFlow<VideoPromptDirectorUiState> = _uiState.asStateFlow()

  fun updateBrief(value: String) {
    _uiState.value = _uiState.value.copy(brief = value, plan = null, error = null)
  }

  fun updateDuration(value: Int) {
    _uiState.value = _uiState.value.copy(durationSeconds = value.coerceIn(2, 120), plan = null)
  }

  fun createPlan(model: Model) {
    val current = _uiState.value
    if (current.isPlanning || current.brief.isBlank()) return
    _uiState.value = current.copy(isPlanning = true, plan = null, error = null)
    viewModelScope.launch {
      try {
        val result = planner.createPlan(
          model = model,
          brief = current.brief,
          durationSeconds = current.durationSeconds,
          coroutineScope = viewModelScope,
        )
        _uiState.value = _uiState.value.copy(isPlanning = false, plan = result)
      } catch (error: Exception) {
        _uiState.value = _uiState.value.copy(
          isPlanning = false,
          error = error.message ?: "Local prompt planning failed.",
        )
      }
    }
  }
}
