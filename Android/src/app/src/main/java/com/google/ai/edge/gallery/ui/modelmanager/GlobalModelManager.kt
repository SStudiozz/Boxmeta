/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ai.edge.gallery.ui.modelmanager

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.automirrored.rounded.ListAlt
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.data.Model
import com.google.ai.edge.gallery.data.RuntimeType
import com.google.ai.edge.gallery.data.Task
import com.google.ai.edge.gallery.proto.ImportedModel
import com.google.ai.edge.gallery.ui.common.TaskIcon
import com.google.ai.edge.gallery.ui.common.modelitem.ModelItem
import kotlin.text.endsWith
import kotlin.text.lowercase
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAG = "AGGlobalMM"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalModelManager(
  viewModel: ModelManagerViewModel,
  navigateUp: () -> Unit,
  onModelSelected: (Task, Model) -> Unit,
  onBenchmarkClicked: (Model) -> Unit,
  modifier: Modifier = Modifier,
  startImport: Boolean = false,
) {
  val uiState by viewModel.uiState.collectAsState()
  val builtInModels = remember { mutableStateListOf<Model>() }
  val importedModels = remember { mutableStateListOf<Model>() }
  val taskCandidates = remember { mutableStateListOf<Task>() }
  var modelForTaskCandidate by remember { mutableStateOf<Model?>(null) }
  var showTaskSelectorBottomSheet by remember { mutableStateOf(false) }
  var showImportModelSheet by remember { mutableStateOf(false) }
  var showUnsupportedFileTypeDialog by remember { mutableStateOf(false) }
  var showUnsupportedWebModelDialog by remember { mutableStateOf(false) }
  val selectedLocalModelFileUri = remember { mutableStateOf<Uri?>(null) }
  val selectedTokenizerFiles = remember { mutableStateOf<Map<String, Uri>>(emptyMap()) }
  // Process standalone model files sequentially, retaining separate per-model config dialogs.
  val pendingModelImports = remember { mutableStateListOf<Pair<Uri, Map<String, Uri>>>() }
  val selectedImportedModelInfo = remember { mutableStateOf<ImportedModel?>(null) }
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  var showImportDialog by remember { mutableStateOf(false) }
  var showImportingDialog by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()
  val context = LocalContext.current
  val snackbarHostState = remember { SnackbarHostState() }
  val modelItemExpandedStates = remember { mutableStateMapOf<String, Boolean>() }

  val promoId = "gm4_banner"
  var showPromo by remember { mutableStateOf(false) }
  LaunchedEffect(Unit) {
    showPromo = !viewModel.dataStoreRepository.hasViewedPromo(promoId = promoId)
  }

  LaunchedEffect(startImport) {
    if (startImport) showImportModelSheet = true
  }

  // Pick a model and its companion files together. MobileMoE requires one .pte plus
  // tokenizer.json, tokenizer_config.json, and special_tokens_map.json.
  val filePickerLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
      if (uris.isNotEmpty()) {
        pendingModelImports.clear()
        val selectedEntries =
          uris.mapNotNull { uri -> getFileName(context = context, uri = uri)?.let { it to uri } }
        val modelEntries =
          selectedEntries.filter { (name, _) ->
            listOf(".pte", ".task", ".litertlm", ".gguf").any {
              name.endsWith(it, ignoreCase = true)
            }
          }

        if (modelEntries.any { it.first.lowercase().contains("-web") }) {
          showUnsupportedWebModelDialog = true
        } else if (
          modelEntries.size == 1 &&
            modelEntries.single().first.endsWith(".pte", ignoreCase = true)
        ) {
          val requiredTokenizerFiles =
            listOf("tokenizer.json", "tokenizer_config.json", "special_tokens_map.json")
          val tokenizerEntries =
            selectedEntries
              .filter { it.first.lowercase() in requiredTokenizerFiles }
              .groupBy { it.first.lowercase() }
          val missingOrDuplicate =
            requiredTokenizerFiles.filter { tokenizerEntries[it]?.size != 1 }

          if (selectedEntries.size != 4 || missingOrDuplicate.isNotEmpty()) {
            scope.launch {
              snackbarHostState.showSnackbar(
                "Select the .pte model and exactly these three files together: " +
                  requiredTokenizerFiles.joinToString()
              )
            }
          } else {
            selectedLocalModelFileUri.value = modelEntries.single().second
            selectedTokenizerFiles.value =
              requiredTokenizerFiles.associateWith { tokenizerEntries.getValue(it).single().second }
            showImportDialog = true
          }
        } else if (
          modelEntries.size > 1 &&
            modelEntries.size == selectedEntries.size &&
            modelEntries.none { it.first.endsWith(".pte", ignoreCase = true) }
        ) {
          selectedLocalModelFileUri.value = modelEntries.first().second
          selectedTokenizerFiles.value = emptyMap()
          pendingModelImports.addAll(
            modelEntries.drop(1).map { it.second to emptyMap<String, Uri>() }
          )
          showImportDialog = true
        } else if (modelEntries.size == 1 && selectedEntries.size == 1) {
          selectedLocalModelFileUri.value = modelEntries.single().second
          selectedTokenizerFiles.value = emptyMap()
          showImportDialog = true
        } else if (modelEntries.isEmpty()) {
          showUnsupportedFileTypeDialog = true
        } else {
          scope.launch {
            snackbarHostState.showSnackbar(
              "For MobileMoE, select one .pte plus all three tokenizer files. Multiple standalone models can be selected together."
            )
          }
        }
      }
    }

  LaunchedEffect(uiState.modelImportingUpdateTrigger) {
    val allModelsSet = mutableSetOf<Model>()
    for (task in uiState.tasks) {
      for (model in task.models) {
        allModelsSet.add(model)
      }
    }
    val sortedModels = allModelsSet.toList().sortedBy { it.displayName.ifEmpty { it.name } }
    builtInModels.clear()
    builtInModels.addAll(sortedModels.filter { !it.imported })
    importedModels.clear()
    importedModels.addAll(sortedModels.filter { it.imported })
  }

  val handleClickModel: (Model) -> Unit = { model ->
    val tasks = viewModel.uiState.value.tasks
    val tasksForModel = tasks.filter { task -> task.models.any { it.name == model.name } }
    // If there is only one task for the model, navigate to the model directly.
    if (tasksForModel.size == 1) {
      onModelSelected(tasksForModel[0], model)
    }
    // If there are multiple tasks for the model, show a bottom sheet for the user to choose which
    // task to use.
    else if (tasksForModel.size > 1) {
      taskCandidates.clear()
      taskCandidates.addAll(tasksForModel)
      modelForTaskCandidate = model
      showTaskSelectorBottomSheet = true
    }
  }

  // Handle system's edge swipe.
  BackHandler { navigateUp() }

  Scaffold(
    modifier = modifier,
    topBar = {
      CenterAlignedTopAppBar(
        title = {
          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              Icon(
                Icons.AutoMirrored.Rounded.ListAlt,
                modifier = Modifier.size(20.dp),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
              )
              Text(
                text =
                  "${stringResource(R.string.drawer_models_label)} (${builtInModels.size + importedModels.size})",
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium,
              )
            }
          }
        },
        // The "action" component at the right.
        actions = {
          IconButton(onClick = { navigateUp() }) {
            Icon(
              imageVector = Icons.Rounded.Close,
              contentDescription = stringResource(R.string.cd_close_icon),
              tint = MaterialTheme.colorScheme.onSurface,
            )
          }
        },
        modifier = modifier,
      )
    },
    floatingActionButton = {
      // A floating action button to show "import model" bottom sheet.
      val cdImportModelFab = stringResource(R.string.cd_import_model_button)
      SmallFloatingActionButton(
        onClick = { showImportModelSheet = true },
        containerColor = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.secondary,
        modifier = Modifier.semantics { contentDescription = cdImportModelFab },
      ) {
        Icon(Icons.Filled.Add, contentDescription = null)
      }
    },
  ) { innerPadding ->
    Box() {
      LazyColumn(
        modifier =
          Modifier.background(MaterialTheme.colorScheme.surfaceContainer)
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = innerPadding.calculateTopPadding()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding =
          PaddingValues(top = 16.dp, bottom = innerPadding.calculateBottomPadding() + 80.dp),
      ) {
        item(key = "promo") {
          AnimatedVisibility(
            visible = showPromo,
            enter = fadeIn() + slideInVertically(initialOffsetY = { -it / 2 }) + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
          ) {
            // Gemma 4 banner removed for Box app
            /*
            PromoBannerGm4(
              onDismiss = {
                showPromo = false
                viewModel.dataStoreRepository.addViewedPromoId(promoId = promoId)
              }
            )
            */
          }
        }

        items(builtInModels) { model ->
          val expanded = modelItemExpandedStates.getOrDefault(model.name, true)
          ModelItem(
            model = model,
            task = null,
            modelManagerViewModel = viewModel,
            onModelClicked = handleClickModel,
            onBenchmarkClicked = onBenchmarkClicked,
            expanded = expanded,
            showBenchmarkButton = model.runtimeType == RuntimeType.LITERT_LM,
            onExpanded = { modelItemExpandedStates[model.name] = it },
          )
        }

        // Imported models.
        if (importedModels.isNotEmpty()) {
          item(key = "imported_models_label") {
            Text(
              stringResource(R.string.model_list_imported_models_title),
              color = MaterialTheme.colorScheme.onSurface,
              style = MaterialTheme.typography.labelLarge,
              modifier = Modifier.padding(horizontal = 16.dp).padding(top = 32.dp, bottom = 8.dp),
            )
          }
        }
        items(importedModels) { model ->
          ModelItem(
            model = model,
            task = null,
            modelManagerViewModel = viewModel,
            onModelClicked = handleClickModel,
            onBenchmarkClicked = onBenchmarkClicked,
            expanded = true,
            showBenchmarkButton = model.runtimeType == RuntimeType.LITERT_LM,
          )
        }
      }

      SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier.align(alignment = Alignment.BottomCenter).padding(bottom = 32.dp),
      )

      // Gradient overlay at the bottom.
      Box(
        modifier =
          Modifier.fillMaxWidth()
            .height(innerPadding.calculateBottomPadding())
            .background(
              Brush.verticalGradient(
                colors = listOf(Color.Transparent, MaterialTheme.colorScheme.surfaceContainer)
              )
            )
            .align(Alignment.BottomCenter)
      )
    }
  }

  if (showTaskSelectorBottomSheet) {
    ModalBottomSheet(
      onDismissRequest = { showTaskSelectorBottomSheet = false },
      sheetState = sheetState,
    ) {
      Column(
        modifier = Modifier.padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          stringResource(R.string.model_manager_select_task_title),
          color = MaterialTheme.colorScheme.onSurface,
          style = MaterialTheme.typography.titleLarge,
          modifier = Modifier.padding(bottom = 8.dp).padding(start = 16.dp),
        )
        for (task in taskCandidates) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier =
              Modifier.fillMaxWidth()
                .clickable {
                  val model = modelForTaskCandidate
                  if (model != null) {
                    onModelSelected(task, model)
                  }
                  scope.launch {
                    sheetState.hide()
                    showTaskSelectorBottomSheet = false
                  }
                }
                .padding(horizontal = 16.dp, vertical = 4.dp),
          ) {
            Text(
              task.label,
              color = MaterialTheme.colorScheme.onSurface,
              style = MaterialTheme.typography.titleMedium,
            )
            TaskIcon(task = task, width = 40.dp)
          }
        }
      }
    }
  }

  // Import model bottom sheet.
  if (showImportModelSheet) {
    ModalBottomSheet(onDismissRequest = { showImportModelSheet = false }, sheetState = sheetState) {
      Text(
        "Import model",
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(vertical = 4.dp, horizontal = 16.dp),
      )
      val cbImportFromLocalFile = stringResource(R.string.cd_import_model_from_local_file_button)
      Box(
        modifier =
          Modifier.clickable {
              scope.launch {
                // Give it sometime to show the click effect.
                delay(200)
                showImportModelSheet = false

                // Show multi-select picker for model bundles and companion files.
                filePickerLauncher.launch(arrayOf("*/*"))
              }
            }
            .semantics {
              role = Role.Button
              contentDescription = cbImportFromLocalFile
            }
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          modifier = Modifier.fillMaxWidth().padding(16.dp),
        ) {
          Icon(Icons.AutoMirrored.Outlined.NoteAdd, contentDescription = null)
          Text("From local model files", modifier = Modifier.clearAndSetSemantics {})
        }
      }
    }
  }

  // Import dialog
  if (showImportDialog) {
    selectedLocalModelFileUri.value?.let { uri ->
      ModelImportDialog(
        uri = uri,
        defaultValues =
          if (getFileName(context = context, uri = uri)?.endsWith(".pte", ignoreCase = true) == true) {
            mapOf(
              com.google.ai.edge.gallery.data.ConfigKeys.COMPATIBLE_ACCELERATORS to com.google.ai.edge.gallery.data.Accelerator.CPU.label,
              com.google.ai.edge.gallery.data.ConfigKeys.SUPPORT_IMAGE to false,
              com.google.ai.edge.gallery.data.ConfigKeys.SUPPORT_AUDIO to false,
            )
          } else {
            emptyMap()
          },
        onDismiss = {
          showImportDialog = false
          pendingModelImports.clear()
        },
        onDone = { rawInfo ->
          val info =
            if (rawInfo.fileName.endsWith(".pte", ignoreCase = true)) {
              rawInfo.toBuilder().setFileName(
                when {
                  rawInfo.fileSize in (850L * 1024 * 1024)..(1200L * 1024 * 1024) -> "MobileMoE-S.pte"
                  rawInfo.fileSize in (1800L * 1024 * 1024)..(2600L * 1024 * 1024) -> "MobileMoE-M.pte"
                  rawInfo.fileSize in (3500L * 1024 * 1024)..(4500L * 1024 * 1024) -> "MobileMoE-L.pte"
                  else -> "MobileMoE-${rawInfo.fileSize / (1024 * 1024)}MB.pte"
                }
              ).build()
            } else {
              rawInfo
            }
          selectedImportedModelInfo.value = info
          showImportDialog = false
          showImportingDialog = true
        },
      )
    }
  }

  // Importing in progress dialog.
  if (showImportingDialog) {
    selectedLocalModelFileUri.value?.let { uri ->
      selectedImportedModelInfo.value?.let { info ->
        ModelImportingDialog(
          uri = uri,
          info = info,
          tokenizerFiles = selectedTokenizerFiles.value,
          onDismiss = {
            showImportingDialog = false
            pendingModelImports.clear()
          },
          onDone = {
            viewModel.addImportedLlmModel(info = it)
            showImportingDialog = false

            if (pendingModelImports.isNotEmpty()) {
              val nextImport = pendingModelImports.removeAt(0)
              selectedLocalModelFileUri.value = nextImport.first
              selectedTokenizerFiles.value = nextImport.second
              selectedImportedModelInfo.value = null
              showImportDialog = true
            } else {
              selectedImportedModelInfo.value = null
              scope.launch { snackbarHostState.showSnackbar("Selected model imports completed") }
            }
          },
        )
      }
    }
  }

  // Alert dialog for unsupported file type.
  if (showUnsupportedFileTypeDialog) {
    AlertDialog(
      icon = {
        Icon(
          Icons.Rounded.Error,
          contentDescription = stringResource(R.string.cd_error),
          tint = MaterialTheme.colorScheme.error,
        )
      },
      onDismissRequest = { showUnsupportedFileTypeDialog = false },
      title = { Text("Unsupported file type") },
      text = { Text("Only \".task\", \".litertlm\", or \".gguf\" file types are supported.") },
      confirmButton = {
        Button(onClick = { showUnsupportedFileTypeDialog = false }) {
          Text(stringResource(R.string.ok))
        }
      },
    )
  }

  // Alert dialog for unsupported web model.
  if (showUnsupportedWebModelDialog) {
    AlertDialog(
      icon = {
        Icon(
          Icons.Rounded.Error,
          contentDescription = stringResource(R.string.cd_error),
          tint = MaterialTheme.colorScheme.error,
        )
      },
      onDismissRequest = { showUnsupportedWebModelDialog = false },
      title = { Text("Unsupported model type") },
      text = { Text("Looks like the model is a web-only model and is not supported by the app.") },
      confirmButton = {
        Button(onClick = { showUnsupportedWebModelDialog = false }) {
          Text(stringResource(R.string.ok))
        }
      },
    )
  }
}

// Helper function to get the file name from a URI
private fun getFileName(context: Context, uri: Uri): String? {
  if (uri.scheme == "content") {
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
      if (cursor.moveToFirst()) {
        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (nameIndex != -1) {
          return cursor.getString(nameIndex)
        }
      }
    }
  } else if (uri.scheme == "file") {
    return uri.lastPathSegment
  }
  return null
}
