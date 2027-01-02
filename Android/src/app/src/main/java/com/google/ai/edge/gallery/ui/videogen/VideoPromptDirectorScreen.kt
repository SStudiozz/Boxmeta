package com.google.ai.edge.gallery.ui.videogen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.google.ai.edge.gallery.data.BuiltInTaskId
import com.google.ai.edge.gallery.ui.modelmanager.ModelInitializationStatusType
import com.google.ai.edge.gallery.ui.modelmanager.ModelManagerViewModel

@Composable
fun VideoPromptDirectorScreen(
  modelManagerViewModel: ModelManagerViewModel,
  viewModel: VideoPromptDirectorViewModel = hiltViewModel(),
) {
  val state by viewModel.uiState.collectAsState()
  val managerState by modelManagerViewModel.uiState.collectAsState()
  val context = LocalContext.current
  val downloadedModels = remember(managerState.modelDownloadStatus, managerState.tasks) {
    modelManagerViewModel.getAllDownloadedModels()
  }
  var selectedModelName by remember { mutableStateOf("") }
  var showGenerator by remember { mutableStateOf(false) }
  var modelMenuExpanded by remember { mutableStateOf(false) }
  LaunchedEffect(downloadedModels) {
    if (downloadedModels.none { it.name == selectedModelName }) {
      selectedModelName = downloadedModels.firstOrNull()?.name.orEmpty()
    }
  }
  val selectedModel = downloadedModels.firstOrNull { it.name == selectedModelName }
  val initialized = selectedModel?.let { managerState.isModelInitialized(it) } == true
  val initStatus = selectedModel?.let { managerState.modelInitializationStatus[it.name]?.status }

  if (showGenerator && state.plan != null) {
    DrishyaVideoGeneratorScreen(plan = state.plan!!, onBack = { showGenerator = false })
    return
  }

  Column(
    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Text("Video Prompt Director", style = MaterialTheme.typography.headlineSmall)
    Text(
      "Turn one long video idea into short, chronological prompts using a local text model.",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    Text("Local planning model", style = MaterialTheme.typography.labelLarge)
    OutlinedButton(
      onClick = { modelMenuExpanded = true },
      modifier = Modifier.fillMaxWidth(),
      enabled = downloadedModels.isNotEmpty() && !state.isPlanning,
    ) {
      Text(selectedModel?.let { it.displayName.ifBlank { it.name } } ?: "No downloaded text models")
    }
    DropdownMenu(
      expanded = modelMenuExpanded,
      onDismissRequest = { modelMenuExpanded = false },
    ) {
      downloadedModels.forEach { model ->
        DropdownMenuItem(
          text = { Text(model.displayName.ifBlank { model.name }) },
          onClick = {
            selectedModelName = model.name
            modelMenuExpanded = false
          },
        )
      }
    }
    if (downloadedModels.isEmpty()) {
      Text(
        "Download a local LLM from one of the AI Chat model lists first.",
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
      )
    }

    OutlinedTextField(
      value = state.brief,
      onValueChange = viewModel::updateBrief,
      modifier = Modifier.fillMaxWidth(),
      label = { Text("Full video idea") },
      placeholder = { Text("Describe the complete sequence from beginning to end...") },
      minLines = 4,
      maxLines = 8,
      enabled = !state.isPlanning,
    )

    Text("Target duration: ${state.durationSeconds} seconds")
    Slider(
      value = state.durationSeconds.toFloat(),
      onValueChange = { viewModel.updateDuration(it.toInt()) },
      valueRange = 2f..120f,
      steps = 117,
      enabled = !state.isPlanning,
    )

    Button(
      onClick = {
        val model = selectedModel ?: return@Button
        if (initialized) {
          viewModel.createPlan(model)
        } else {
          val ownerTask = managerState.tasks.firstOrNull { task ->
            task.id == BuiltInTaskId.LLM_CHAT && task.models.any { it.name == model.name }
          } ?: managerState.tasks.firstOrNull { task ->
            task.models.any { it.name == model.name }
          }
          if (ownerTask != null) {
            modelManagerViewModel.initializeModel(context, ownerTask, model)
          }
        }
      },
      modifier = Modifier.fillMaxWidth(),
      enabled = selectedModel != null && state.brief.isNotBlank() && !state.isPlanning &&
        initStatus != ModelInitializationStatusType.INITIALIZING,
    ) {
      when {
        state.isPlanning -> CircularProgressIndicator()
        initStatus == ModelInitializationStatusType.INITIALIZING -> Text("Loading local model…")
        initialized -> Text("Plan video scenes locally")
        else -> Text("Load local planning model")
      }
    }

    if (initStatus == ModelInitializationStatusType.ERROR) {
      Text(
        selectedModel?.let { managerState.modelInitializationStatus[it.name]?.error }.orEmpty(),
        color = MaterialTheme.colorScheme.error,
      )
    }
    state.error?.let {
      Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }

    state.plan?.let { plan ->
      HorizontalDivider()
      Text("Scene plan", style = MaterialTheme.typography.titleLarge)
      Text(
        "${plan.scenes.size} scenes · ${plan.generatedDurationSeconds} seconds · generated with ${selectedModel?.let { it.displayName.ifBlank { it.name } } ?: "local model"}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      plan.scenes.forEach { scene ->
        Card(modifier = Modifier.fillMaxWidth()) {
          Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              Text("Scene ${scene.index + 1}", style = MaterialTheme.typography.titleSmall)
              Text(
                "${scene.durationSeconds}s",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
              )
            }
            Text(scene.prompt, style = MaterialTheme.typography.bodyMedium)
          }
        }
      }
      Button(
        onClick = {
          val model = selectedModel
          val ownerTask = model?.let { selected ->
            managerState.tasks.firstOrNull { task -> task.models.any { it.name == selected.name } }
          }
          if (model != null && model.instance != null && ownerTask != null) {
            modelManagerViewModel.cleanupModel(context, ownerTask, model) {
              android.os.Handler(android.os.Looper.getMainLooper()).post {
                showGenerator = true
              }
            }
          } else {
            showGenerator = true
          }
        },
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text("Unload planning model and generate video")
      }
    }
    Spacer(Modifier.height(24.dp))
  }
}
