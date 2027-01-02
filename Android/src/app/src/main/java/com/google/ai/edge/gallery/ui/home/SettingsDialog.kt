/*
 * Copyright 2025 Google LLC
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

package com.google.ai.edge.gallery.ui.home

import com.google.android.gms.oss.licenses.OssLicensesMenuActivity
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MultiChoiceSegmentedButtonRow
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.fragment.app.FragmentActivity
import com.google.ai.edge.gallery.BuildConfig
import com.google.ai.edge.gallery.R
import com.google.ai.edge.gallery.data.ConfigKeys
import com.google.ai.edge.gallery.proto.Theme
import com.google.ai.edge.gallery.security.BiometricEncryptionManager
import com.google.ai.edge.gallery.security.PassphraseHolder
import com.google.ai.edge.gallery.security.SecurityUtils
import com.google.ai.edge.gallery.ui.common.ClickableLink
import com.google.ai.edge.gallery.ui.common.tos.AppTosDialog
import com.google.ai.edge.gallery.ui.modelmanager.ModelManagerViewModel
import com.google.ai.edge.gallery.ui.theme.ThemeSettings
import com.google.ai.edge.gallery.ui.render.RenderResolutionPreset
import com.google.ai.edge.gallery.ui.render.RenderResolutionSettings
import com.google.ai.edge.gallery.ui.theme.labelSmallNarrow
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.google.ai.edge.gallery.runtime.KvCacheManager
import com.google.ai.edge.gallery.runtime.GgufRuntimeSettingsStore
import com.google.ai.edge.gallery.ui.llmchat.CceSettings
import com.google.ai.edge.gallery.runtime.LlamaCppModelHelper

private val THEME_OPTIONS = listOf(Theme.THEME_AUTO, Theme.THEME_LIGHT, Theme.THEME_DARK)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsDialog(
  curThemeOverride: Theme,
  modelManagerViewModel: ModelManagerViewModel,
  onDismissed: () -> Unit,
) {
  var selectedTheme by remember { mutableStateOf(curThemeOverride) }
  var hfToken by remember { mutableStateOf(modelManagerViewModel.getTokenStatusAndData().data) }
  val dateFormatter = remember {
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
      .withZone(ZoneId.systemDefault())
      .withLocale(Locale.getDefault())
  }
  var customHfToken by remember { mutableStateOf("") }
  var isFocused by remember { mutableStateOf(false) }
  val focusRequester = remember { FocusRequester() }
  val interactionSource = remember { MutableInteractionSource() }
  var showTos by remember { mutableStateOf(false) }
  val context = LocalContext.current
  val modelManagerUiState by modelManagerViewModel.uiState.collectAsState()
  val selectedModel = modelManagerUiState.selectedModel
  val selectedMaxTokens = selectedModel.getIntConfigValue(
    ConfigKeys.MAX_TOKENS, selectedModel.llmMaxToken
  ).takeIf { it > 0 } ?: selectedModel.llmMaxToken.takeIf { it > 0 }
  var selectedRenderResolution by remember { mutableStateOf(RenderResolutionSettings.get(context)) }
  var kvCacheEnabled by remember { mutableStateOf(KvCacheManager.isEnabled(context)) }
  var ggufSettings by remember { mutableStateOf(GgufRuntimeSettingsStore.read(context)) }
  val ggufThreadLimit = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
  var cceTokenThreshold by remember { mutableStateOf(CceSettings.getTokenThreshold(context)) }
  LaunchedEffect(selectedMaxTokens) {
    selectedMaxTokens?.let { cceTokenThreshold = CceSettings.getTokenThreshold(context, it) }
  }
  var kvCacheStats by remember { mutableStateOf(KvCacheManager.Stats(0, 0L)) }
  var kvCacheEntries by remember { mutableStateOf(emptyList<KvCacheManager.Entry>()) }
  var showClearKvCacheDialog by remember { mutableStateOf(false) }
  var clearingKvCache by remember { mutableStateOf(false) }
  val settingsScope = rememberCoroutineScope()
  LaunchedEffect(context) {
    kvCacheStats = withContext(Dispatchers.IO) { KvCacheManager.getStats(context) }
    kvCacheEntries = withContext(Dispatchers.IO) { KvCacheManager.getEntries(context) }
  }

  Dialog(onDismissRequest = onDismissed) {
    val focusManager = LocalFocusManager.current
    Card(
      modifier =
        Modifier.fillMaxWidth().clickable(
          interactionSource = interactionSource,
          indication = null, // Disable the ripple effect
        ) {
          focusManager.clearFocus()
        },
      shape = RoundedCornerShape(16.dp),
    ) {
      Column(
        modifier = Modifier.padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        // Dialog title and subtitle.
        Column {
          Text(
            "Settings",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(bottom = 8.dp),
          )
          // Subtitle.
          Text(
            "App version: ${BuildConfig.VERSION_NAME}",
            style = labelSmallNarrow,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.offset(y = (-6).dp),
          )
        }

        Column(
          modifier = Modifier.verticalScroll(rememberScrollState()).weight(1f, fill = false),
          verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
          // Theme switcher.
          Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            Text(
              "Theme",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            MultiChoiceSegmentedButtonRow {
              THEME_OPTIONS.forEachIndexed { index, theme ->
                SegmentedButton(
                  shape =
                    SegmentedButtonDefaults.itemShape(index = index, count = THEME_OPTIONS.size),
                  onCheckedChange = {
                    selectedTheme = theme

                    // Update theme settings.
                    // This will update app's theme.
                    ThemeSettings.themeOverride.value = theme

                    // Save to data store.
                    modelManagerViewModel.saveThemeOverride(theme)

                    // Update ui mode.
                    //
                    // This is necessary to make other Activities launched from MainActivity to have
                    // the correct theme.
                    val uiModeManager =
                      context.applicationContext.getSystemService(Context.UI_MODE_SERVICE)
                        as UiModeManager
                    if (theme == Theme.THEME_AUTO) {
                      uiModeManager.setApplicationNightMode(UiModeManager.MODE_NIGHT_AUTO)
                    } else if (theme == Theme.THEME_LIGHT) {
                      uiModeManager.setApplicationNightMode(UiModeManager.MODE_NIGHT_NO)
                    } else {
                      uiModeManager.setApplicationNightMode(UiModeManager.MODE_NIGHT_YES)
                    }
                  },
                  checked = theme == selectedTheme,
                  label = { Text(themeLabel(theme)) },
                )
              }
            }
          }

          // The Tiny Garden scene is drawn through 256x256 OffscreenCanvas and display canvas
          // backing stores. The startup hook scales both while preserving logical coordinates.
          Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            Text(
              "Tiny Garden internal resolution",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            Text(
              "100% = 256×256, 75% = 192×192, 50% = 128×128 raster backing. Display size, Compose UI, and touch targets stay unchanged. Applies on next launch.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
              RenderResolutionPreset.values().forEachIndexed { index, preset ->
                SegmentedButton(
                  selected = preset == selectedRenderResolution,
                  onClick = {
                    selectedRenderResolution = preset
                    RenderResolutionSettings.save(context, preset)
                  },
                  shape = SegmentedButtonDefaults.itemShape(
                    index = index,
                    count = RenderResolutionPreset.values().size,
                  ),
                  label = { Text(preset.label) },
                )
              }
            }
          }

          // App-wide llama.cpp / GGUF runtime settings.
          Column(
            modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Text(
              "GGUF Models",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            Text(
              "Advanced llama.cpp settings. Changes apply the next time a GGUF model is loaded.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // A persisted 0 may come from the old CPU/GPU toggle; CPU-only is now
            // controlled by the model-level Accelerator selector.
            val configuredGpuLayers =
              ggufSettings.gpuLayers.takeIf { it > 0 }?.coerceIn(1, 99) ?: 99
            Text(
              "Vulkan GPU layers: ${if (configuredGpuLayers == 99) "All" else configuredGpuLayers}",
              style = MaterialTheme.typography.bodyMedium,
            )
            Text(
              "1–98 = partial offload · 99 = all layers. Choose CPU in Model Settings for CPU-only.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
              value = configuredGpuLayers.toFloat(),
              onValueChange = { ggufSettings = ggufSettings.copy(gpuLayers = it.roundToInt()) },
              onValueChangeFinished = { GgufRuntimeSettingsStore.save(context, ggufSettings) },
              valueRange = 1f..99f,
              steps = 97,
            )

            Text("Generation CPU threads: ${ggufSettings.cpuThreads}", style = MaterialTheme.typography.bodyMedium)
            Slider(
              value = ggufSettings.cpuThreads.coerceIn(1, ggufThreadLimit).toFloat(),
              onValueChange = { ggufSettings = ggufSettings.copy(cpuThreads = it.roundToInt()) },
              onValueChangeFinished = { GgufRuntimeSettingsStore.save(context, ggufSettings) },
              valueRange = 1f..ggufThreadLimit.toFloat(),
              steps = (ggufThreadLimit - 2).coerceAtLeast(0),
            )

            Text("Prompt-processing CPU threads: ${ggufSettings.cpuThreadsBatch}", style = MaterialTheme.typography.bodyMedium)
            Slider(
              value = ggufSettings.cpuThreadsBatch.coerceIn(1, ggufThreadLimit).toFloat(),
              onValueChange = { ggufSettings = ggufSettings.copy(cpuThreadsBatch = it.roundToInt()) },
              onValueChangeFinished = { GgufRuntimeSettingsStore.save(context, ggufSettings) },
              valueRange = 1f..ggufThreadLimit.toFloat(),
              steps = (ggufThreadLimit - 2).coerceAtLeast(0),
            )

            Text("Maximum prompt batch size: ${ggufSettings.maxBatchSize}", style = MaterialTheme.typography.bodyMedium)
            Slider(
              value = ggufSettings.maxBatchSize.toFloat(),
              onValueChange = { ggufSettings = ggufSettings.copy(maxBatchSize = it.roundToInt()) },
              onValueChangeFinished = { GgufRuntimeSettingsStore.save(context, ggufSettings) },
              valueRange = 32f..4096f,
            )

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text("Override context size", style = MaterialTheme.typography.bodyMedium)
                Text(
                  if (ggufSettings.contextSize == 0) "Use the context length stored in each GGUF model."
                  else "Override: ${ggufSettings.contextSize} tokens.",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              androidx.compose.material3.Switch(
                checked = ggufSettings.contextSize > 0,
                onCheckedChange = {
                  ggufSettings = ggufSettings.copy(contextSize = if (it) 2048 else 0)
                  GgufRuntimeSettingsStore.save(context, ggufSettings)
                },
              )
            }
            if (ggufSettings.contextSize > 0) {
              Slider(
                value = ggufSettings.contextSize.toFloat(),
                onValueChange = { ggufSettings = ggufSettings.copy(contextSize = it.roundToInt()) },
                onValueChangeFinished = { GgufRuntimeSettingsStore.save(context, ggufSettings) },
                valueRange = 512f..8192f,
              )
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text("Memory mapping (mmap)", style = MaterialTheme.typography.bodyMedium)
                Text("Recommended for loading model files.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
              }
              androidx.compose.material3.Switch(
                checked = ggufSettings.useMmap,
                onCheckedChange = {
                  ggufSettings = ggufSettings.copy(useMmap = it)
                  GgufRuntimeSettingsStore.save(context, ggufSettings)
                },
              )
            }
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text("Lock model pages in memory (mlock)", style = MaterialTheme.typography.bodyMedium)
                Text("May increase memory pressure; disabled by default.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
              }
              androidx.compose.material3.Switch(
                checked = ggufSettings.useMlock,
                onCheckedChange = {
                  ggufSettings = ggufSettings.copy(useMlock = it)
                  GgufRuntimeSettingsStore.save(context, ggufSettings)
                },
              )
            }

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text("Q8 KV cache", style = MaterialTheme.typography.bodyMedium)
                Text(
                  "Use 8-bit key/value cache to reduce memory use. May affect speed or output slightly.",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              androidx.compose.material3.Switch(
                checked = ggufSettings.useQ8KvCache,
                onCheckedChange = {
                  ggufSettings = ggufSettings.copy(useQ8KvCache = it)
                  GgufRuntimeSettingsStore.save(context, ggufSettings)
                },
              )
            }
          }

          // Automatic conversation compaction threshold.
          Column(
            modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Text(
              "Conversation compaction",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            Text(
              "CCE compresses chat history when its estimated token count exceeds this limit. Applies to GGUF, LiteRT and PTE text chats.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (selectedMaxTokens != null) {
              val minimumThreshold = minOf(512, selectedMaxTokens)
              val displayedThreshold =
                cceTokenThreshold.coerceIn(minimumThreshold, selectedMaxTokens)
              Slider(
                value = displayedThreshold.toFloat(),
                onValueChange = { cceTokenThreshold = it.roundToInt() },
                onValueChangeFinished = {
                  CceSettings.setTokenThreshold(context, cceTokenThreshold, selectedMaxTokens)
                },
                valueRange = minimumThreshold.toFloat()..selectedMaxTokens.toFloat(),
              )
              Text(
                "Selected threshold: $displayedThreshold / $selectedMaxTokens tokens",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            } else {
              Text(
                "Select a model with a configured max-token limit to adjust this threshold.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }

          // Persistent GGUF KV cache management.
          Column(
            modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Text(
              "Persistent KV cache",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            Text(
              "Stores reusable GGUF conversation snapshots directly in app-private storage. You can clear individual conversations or the entire cache here.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Column(modifier = Modifier.weight(1f)) {
                Text("Enable persistent cache", style = MaterialTheme.typography.bodyMedium)
                Text(
                  "Applies the next time a GGUF model is initialized.",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
              androidx.compose.material3.Switch(
                checked = kvCacheEnabled,
                onCheckedChange = {
                  kvCacheEnabled = it
                  KvCacheManager.setEnabled(context, it)
                },
              )
            }
            Text(
              "${kvCacheStats.fileCount} snapshots · ${formatKvCacheBytes(kvCacheStats.totalBytes)} used",
              style = MaterialTheme.typography.bodyMedium,
            )
            if (kvCacheEntries.isNotEmpty()) {
              Text("Saved conversations", style = MaterialTheme.typography.bodySmall)
              kvCacheEntries.forEach { entry ->
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  Column(modifier = Modifier.weight(1f)) {
                    Text(
                      "Conversation ${entry.key.removeSuffix(".state").substringAfter('_')}",
                      style = MaterialTheme.typography.bodySmall,
                      maxLines = 1,
                    )
                    Text(
                      formatKvCacheBytes(entry.sizeBytes),
                      style = MaterialTheme.typography.labelSmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  }
                  TextButton(
                    enabled = !clearingKvCache,
                    onClick = {
                      clearingKvCache = true
                      settingsScope.launch {
                        val deleted = try {
                          withContext(Dispatchers.IO) {
                            LlamaCppModelHelper.clearCacheEntry(context, entry.key)
                          }
                        } catch (_: Exception) {
                          false
                        }
                        kvCacheStats = withContext(Dispatchers.IO) {
                          KvCacheManager.getStats(context)
                        }
                        kvCacheEntries = withContext(Dispatchers.IO) {
                          KvCacheManager.getEntries(context)
                        }
                        clearingKvCache = false
                        if (!deleted) {
                          android.widget.Toast.makeText(
                            context,
                            "Could not delete this cache. Stop active GGUF generation first.",
                            android.widget.Toast.LENGTH_LONG,
                          ).show()
                        }
                      }
                    },
                  ) { Text("Delete") }
                }
              }
            }
            OutlinedButton(
              onClick = { showClearKvCacheDialog = true },
              enabled = kvCacheStats.fileCount > 0 && !clearingKvCache,
            ) {
              Text(if (clearingKvCache) "Clearing…" else "Clear all KV cache")
            }
          }

          // HF Token management.
          Column(
            modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Text(
              "HuggingFace access token",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            // Show the start of the token.
            val curHfToken = hfToken
            if (curHfToken != null && curHfToken.accessToken.isNotEmpty()) {
              Text(
                curHfToken.accessToken.substring(0, min(16, curHfToken.accessToken.length)) + "...",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              Text(
                "Expires at: ${dateFormatter.format(Instant.ofEpochMilli(curHfToken.expiresAtMs))}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            } else {
              Text(
                "Not available",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              Text(
                "The token will be automatically retrieved when a gated model is downloaded",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
              OutlinedButton(
                onClick = {
                  modelManagerViewModel.clearAccessToken()
                  hfToken = null
                },
                enabled = curHfToken != null,
              ) {
                Text("Clear")
              }
              val handleSaveToken = {
                modelManagerViewModel.saveAccessToken(
                  accessToken = customHfToken,
                  refreshToken = "",
                  expiresAt = System.currentTimeMillis() + 1000L * 60 * 60 * 24 * 365 * 10,
                )
                hfToken = modelManagerViewModel.getTokenStatusAndData().data
                focusManager.clearFocus()
              }
              BasicTextField(
                value = customHfToken,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { handleSaveToken() }),
                modifier =
                  Modifier.fillMaxWidth()
                    .padding(top = 4.dp)
                    .focusRequester(focusRequester)
                    .onFocusChanged { isFocused = it.isFocused },
                onValueChange = { customHfToken = it },
                textStyle = TextStyle(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
              ) { innerTextField ->
                Box(
                  modifier =
                    Modifier.border(
                        width = if (isFocused) 2.dp else 1.dp,
                        color =
                          if (isFocused) MaterialTheme.colorScheme.primary
                          else MaterialTheme.colorScheme.outline,
                        shape = CircleShape,
                      )
                      .height(40.dp),
                  contentAlignment = Alignment.CenterStart,
                ) {
                  Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.padding(start = 16.dp).weight(1f)) {
                      if (customHfToken.isEmpty()) {
                        Text(
                          "Enter token manually",
                          color = MaterialTheme.colorScheme.onSurfaceVariant,
                          style = MaterialTheme.typography.bodySmall,
                        )
                      }
                      innerTextField()
                    }
                    if (customHfToken.isNotEmpty()) {
                      IconButton(modifier = Modifier.offset(x = 1.dp), onClick = handleSaveToken) {
                        Icon(
                          Icons.Rounded.CheckCircle,
                          contentDescription = stringResource(R.string.cd_done_icon),
                        )
                      }
                    }
                  }
                }
              }
            }
          }

          // Box: Biometric lock toggle
          val dbEncEnabled by BiometricEncryptionManager.isEnabledFlow.collectAsState()
          Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            Text(
              "Biometric lock",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            Text(
              if (dbEncEnabled) "Covered by database encryption — disable that first to use this."
              else "Require biometric authentication to access the app.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val biometricLockEnabled = remember { mutableStateOf(com.google.ai.edge.gallery.security.AppLockManager.isBiometricLockEnabled()) }
            Row(
              modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                if (biometricLockEnabled.value) "Enabled" else "Disabled",
                style = MaterialTheme.typography.bodyMedium,
                color = if (dbEncEnabled) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                        else MaterialTheme.colorScheme.onSurface,
              )
              androidx.compose.material3.Switch(
                checked = biometricLockEnabled.value,
                enabled = !dbEncEnabled,
                onCheckedChange = {
                  com.google.ai.edge.gallery.security.AppLockManager.setBiometricLockEnabled(context, it)
                  biometricLockEnabled.value = it
                },
              )
            }
          }

          // Box: Allow screenshots toggle
          Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            Text(
              "Allow screenshots",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            Text(
              "Allow the app to appear in screenshots and screen recordings. Off by default for privacy.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val screenshotsEnabled = remember {
              mutableStateOf(com.google.ai.edge.gallery.security.AppLockManager.isScreenshotsEnabled())
            }
            Row(
              modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                if (screenshotsEnabled.value) "Enabled" else "Disabled",
                style = MaterialTheme.typography.bodyMedium,
              )
              androidx.compose.material3.Switch(
                checked = screenshotsEnabled.value,
                onCheckedChange = {
                  com.google.ai.edge.gallery.security.AppLockManager.setScreenshotsEnabled(context, it)
                  screenshotsEnabled.value = it
                },
              )
            }
          }

          // Box: Biometric database encryption toggle
          BiometricEncryptionSection(context)

          // Box: Offline mode toggle
          Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            Text(
              "Offline mode",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            Text(
              "Block all network requests. Models must be pre-downloaded.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val offlineEnabled = com.google.ai.edge.gallery.security.OfflineMode.isEnabled.collectAsState()
            Row(
              modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                if (offlineEnabled.value) "Enabled" else "Disabled",
                style = MaterialTheme.typography.bodyMedium,
              )
              androidx.compose.material3.Switch(
                checked = offlineEnabled.value,
                onCheckedChange = {
                  com.google.ai.edge.gallery.security.OfflineMode.setEnabled(context, it)
                },
              )
            }
          }

          // Box: Privacy notice
          Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            Text(
              "Privacy",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            Text(
              "Box is a privacy-focused fork of Google AI Edge Gallery. " +
                "Chat history is encrypted with SQLCipher. " +
                "Biometric authentication protects app access. " +
                "Not affiliated with Google.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }

          // Third party licenses.
          Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            Text(
              "Third-party libraries",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            OutlinedButton(
              onClick = {
                // Create an Intent to launch a license viewer that displays a list of
                // third-party library names. Clicking a name will show its license content.
                val intent = Intent(context, OssLicensesMenuActivity::class.java)
                context.startActivity(intent)
              }
            ) {
              Text("View licenses")
            }
          }

          // About
          Column(
            modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Text(
              "About",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            Text(
              "Developed by Jegly",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
              "Box fork version: v1.0.1",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ClickableLink(
              url = "https://github.com/jegly",
              linkText = "github.com/jegly",
              modifier = Modifier.padding(top = 2.dp),
            )
            ClickableLink(
              url = "https://www.jegly.xyz",
              linkText = "www.jegly.xyz",
              modifier = Modifier.padding(top = 2.dp),
            )
          }

          // Privacy & Legal
          Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            Text(
              "Privacy & Legal",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
            )
            // Removed "View App Terms of Service" button
            ClickableLink(
              url = "https://ai.google.dev/gemma/terms",
              linkText = stringResource(R.string.tos_dialog_title_gemma),
              modifier = Modifier.padding(top = 4.dp),
            )
            ClickableLink(
              url = "https://ai.google.dev/gemma/prohibited_use_policy",
              linkText = stringResource(R.string.settings_dialog_gemma_prohibited_use_policy),
              modifier = Modifier.padding(top = 8.dp),
            )
          }
        }

        // Button row.
        Row(
          modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
          horizontalArrangement = Arrangement.End,
        ) {
          // Close button
          Button(onClick = { onDismissed() }) { Text("Close") }
        }
      }
    }
  }

  if (showClearKvCacheDialog) {
    AlertDialog(
      onDismissRequest = { if (!clearingKvCache) showClearKvCacheDialog = false },
      title = { Text("Clear persistent KV cache?") },
      text = {
        Text(
          "This deletes all saved GGUF KV snapshots. Chat history and downloaded models remain untouched. Stop active GGUF generation first."
        )
      },
      confirmButton = {
        TextButton(
          enabled = !clearingKvCache,
          onClick = {
            clearingKvCache = true
            settingsScope.launch {
              val cleared = try {
                withContext(Dispatchers.IO) {
                  LlamaCppModelHelper.clearAllPersistentCache(context)
                }
              } catch (_: Exception) {
                false
              }
              kvCacheStats = withContext(Dispatchers.IO) { KvCacheManager.getStats(context) }
              kvCacheEntries = withContext(Dispatchers.IO) { KvCacheManager.getEntries(context) }
              clearingKvCache = false
              showClearKvCacheDialog = false
              if (!cleared) {
                android.widget.Toast.makeText(context, "Some cache files could not be deleted", android.widget.Toast.LENGTH_LONG).show()
              }
            }
          },
        ) { Text("Clear cache") }
      },
      dismissButton = {
        TextButton(onClick = { showClearKvCacheDialog = false }) { Text("Cancel") }
      },
    )
  }

  if (showTos) {
    AppTosDialog(onTosAccepted = { showTos = false }, viewingMode = true)
  }
}

@Composable
private fun BiometricEncryptionSection(context: Context) {
    // LocalContext inside a Compose Dialog is a ContextThemeWrapper, not FragmentActivity directly.
    // Unwrap the chain to find the real activity.
    val activity = remember(context) {
        var ctx: android.content.Context = context
        while (ctx is android.content.ContextWrapper && ctx !is FragmentActivity) {
            ctx = ctx.baseContext
        }
        ctx as? FragmentActivity
    }
    var isEnabled by remember { mutableStateOf(BiometricEncryptionManager.isEnabled(context)) }
    var hardwareLevel by remember {
        mutableStateOf(if (isEnabled) BiometricEncryptionManager.getHardwareLevel() else "")
    }
    var showEnableDialog by remember { mutableStateOf(false) }
    var showDisableDialog by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Text(
            "Biometric database encryption",
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
        )
        Text(
            "Protect the database key with biometrics. If your biometrics change, you may lose access to chat history.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (isEnabled && hardwareLevel.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (hardwareLevel == "StrongBox") Icons.Rounded.Security else Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(end = 4.dp),
                )
                Text(
                    "Protected by $hardwareLevel",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        if (statusText.isNotEmpty()) {
            Text(
                statusText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (isEnabled) "Enabled" else "Disabled",
                style = MaterialTheme.typography.bodyMedium,
            )
            androidx.compose.material3.Switch(
                checked = isEnabled,
                onCheckedChange = {
                    statusText = ""
                    if (it) showEnableDialog = true else showDisableDialog = true
                },
            )
        }
    }

    if (showEnableDialog) {
        AlertDialog(
            onDismissRequest = { showEnableDialog = false },
            title = { Text("Enable biometric encryption?") },
            text = {
                Text(
                    "Your database key will be encrypted with your biometrics. " +
                    "If you change or remove your biometrics, you will lose access to your chat history.\n\n" +
                    "Biometric lock will be disabled automatically (database encryption already protects app access).\n\n" +
                    "Export important chats before enabling."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showEnableDialog = false
                    if (activity == null) return@TextButton
                    BiometricEncryptionManager.promptEncrypt(
                        activity = activity,
                        onSuccess = { cipher ->
                            val plain = SecurityUtils.getOrCreatePlainPassphrase(context)
                            BiometricEncryptionManager.storeEncryptedPassphrase(context, cipher, plain)
                            SecurityUtils.clearPlainPassphrase(context)
                            PassphraseHolder.set(plain)
                            isEnabled = true
                            hardwareLevel = BiometricEncryptionManager.getHardwareLevel()
                            // Biometric lock is redundant when DB encryption is active — disable it.
                            com.google.ai.edge.gallery.security.AppLockManager.setBiometricLockEnabled(context, false)
                        },
                        onFailure = { _, _ -> statusText = "Authentication failed" },
                        onError = { _, msg -> statusText = msg.toString() },
                    )
                }) {
                    Text("Enable")
                }
            },
            dismissButton = {
                TextButton(onClick = { showEnableDialog = false }) { Text("Cancel") }
            },
        )
    }

    if (showDisableDialog) {
        AlertDialog(
            onDismissRequest = { showDisableDialog = false },
            title = { Text("Disable biometric encryption?") },
            text = { Text("Authenticate to confirm. The database key will be stored without biometric protection.") },
            confirmButton = {
                TextButton(onClick = {
                    showDisableDialog = false
                    if (activity == null) return@TextButton
                    BiometricEncryptionManager.promptDecrypt(
                        activity = activity,
                        context = context,
                        onSuccess = { cipher ->
                            val plain = BiometricEncryptionManager.decryptPassphrase(context, cipher)
                            SecurityUtils.storePlainPassphrase(context, plain)
                            BiometricEncryptionManager.disable(context)
                            PassphraseHolder.clear()
                            isEnabled = false
                            hardwareLevel = ""
                        },
                        onFailure = { _, _ -> statusText = "Authentication failed" },
                        onError = { _, msg -> statusText = msg.toString() },
                    )
                }) {
                    Text("Disable")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDisableDialog = false }) { Text("Cancel") }
            },
        )
    }
}

private fun themeLabel(theme: Theme): String {
  return when (theme) {
    Theme.THEME_AUTO -> "Auto"
    Theme.THEME_LIGHT -> "Light"
    Theme.THEME_DARK -> "Dark"
    else -> "Unknown"
  }
}


private fun formatKvCacheBytes(bytes: Long): String {
  if (bytes < 1024L) return "$bytes B"
  if (bytes < 1024L * 1024L) return "%.1f KB".format(bytes / 1024.0)
  return "%.1f MB".format(bytes / (1024.0 * 1024.0))
}
