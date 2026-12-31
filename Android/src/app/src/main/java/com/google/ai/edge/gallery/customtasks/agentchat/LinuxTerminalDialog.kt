package com.google.ai.edge.gallery.customtasks.agentchat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun LinuxTerminalDialog(
  installed: Boolean,
  busy: Boolean,
  status: String,
  output: String,
  workspaceName: String,
  availableCores: List<Int>,
  selectedCpuCore: Int,
  memoryLimitMiB: Int,
  swapLimitMiB: Int,
  onSelectCpuCore: (Int) -> Unit,
  onSaveMemoryLimit: (Int) -> Unit,
  onSaveSwapLimit: (Int) -> Unit,
  onChooseWorkspace: () -> Unit,
  onInstall: () -> Unit,
  onRunCommand: (String) -> Unit,
  onStopSession: () -> Unit,
  onDismiss: () -> Unit,
) {
  var command by remember { mutableStateOf("") }
  var coreMenuExpanded by remember { mutableStateOf(false) }
  var memoryInput by remember(memoryLimitMiB) { mutableStateOf(memoryLimitMiB.toString()) }
  var memoryInputError by remember { mutableStateOf(false) }
  var swapInput by remember(swapLimitMiB) { mutableStateOf(swapLimitMiB.toString()) }
  var swapInputError by remember { mutableStateOf(false) }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Agent Linux workspace") },
    text = {
      Column(
        modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp)
          .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Text("Alpine Linux ARM64 · persistent shell · Python · FFmpeg · Git · PRoot")
        Text(status)
        Text("Workspace folder: $workspaceName")
        Text("CPU affinity · one logical core")
        androidx.compose.foundation.layout.Box {
          Button(onClick = { coreMenuExpanded = true }, enabled = !busy) {
            Text("CPU $selectedCpuCore")
          }
          DropdownMenu(
            expanded = coreMenuExpanded,
            onDismissRequest = { coreMenuExpanded = false },
          ) {
            availableCores.forEach { core ->
              DropdownMenuItem(
                text = { Text("CPU $core") },
                onClick = {
                  coreMenuExpanded = false
                  onSelectCpuCore(core)
                },
              )
            }
          }
        }
        Text("Guest RAM limit · aggregate process-tree resident memory")
        OutlinedTextField(
          value = memoryInput,
          onValueChange = {
            memoryInput = it.filter { char -> char.isDigit() }.take(4)
            memoryInputError = false
          },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("RAM limit (MiB)") },
          supportingText = { Text("32–2048 MiB. Default: 150 MiB.") },
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
          singleLine = true,
          enabled = !busy,
          isError = memoryInputError,
        )
        Button(
          onClick = {
            val value = memoryInput.toIntOrNull()
            if (value == null || value !in 32..2048) {
              memoryInputError = true
            } else {
              memoryInputError = false
              onSaveMemoryLimit(value)
            }
          },
          enabled = !busy && (memoryInput.toIntOrNull()?.let { it in 32..2048 } == true),
) { Text("Apply RAM limit") }
        Text("Guest swap limit · kernel-enforced when a dedicated cgroup v2 is available")
        OutlinedTextField(
          value = swapInput,
          onValueChange = {
            swapInput = it.filter { char -> char.isDigit() }.take(4)
            swapInputError = false
          },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("Swap limit (MiB)") },
          supportingText = { Text("0–4096 MiB. Default: 1200 MiB. 0 disables guest swap if enforcement is available.") },
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
          singleLine = true,
          enabled = !busy,
          isError = swapInputError,
        )
        Button(
          onClick = {
            val value = swapInput.toIntOrNull()
            if (value == null || value !in 0..4096) {
              swapInputError = true
            } else {
              swapInputError = false
              onSaveSwapLimit(value)
            }
          },
          enabled = !busy && (swapInput.toIntOrNull()?.let { it in 0..4096 } == true),
        ) { Text("Apply swap limit") }
        Text("Choose a dedicated folder. Boxmeta receives persistent read/write access; files sync before and after commands. The workspace contains README.md, AGENT_MEMORY.md, TOOLS.md, projects/, notes/ and recovery snapshots.")
        Button(onClick = onStopSession, enabled = !busy) {
          Text("Stop background Linux session")
        }
        Button(onClick = onChooseWorkspace, enabled = !busy) {
          Text("Choose workspace folder")
        }
        Button(onClick = onInstall, enabled = !busy) {
          Text(
            if (busy) "Setting up…"
            else if (installed) "Update / repair Linux tools"
            else "Install Alpine (about 4 MB download)"
          )
        }
        OutlinedTextField(
          value = command,
          onValueChange = { command = it.take(4096) },
          modifier = Modifier.fillMaxWidth(),
          label = { Text("Command") },
          placeholder = { Text("pwd && ls -la") },
          enabled = installed && !busy,
          minLines = 2,
          maxLines = 5,
        )
        Button(
          onClick = {
            onRunCommand(command)
            command = ""
          },
          enabled = installed && !busy && command.isNotBlank(),
        ) {
          Text("Request command")
        }
        Text("Built-in tools: Python 3 + pip, BeautifulSoup, lxml, FFmpeg, Git, curl/wget, jq, Bash, archive tools, editors, process tools and w3m text browser. Run boxmeta status or boxmeta snapshot create NAME. CPU affinity pins the Linux process tree to the selected logical CPU. Dedicated cgroup v2 can enforce hard RAM and swap caps when Android delegates the memory controller; otherwise RAM uses process-tree monitoring and isolated swap is unavailable. An ongoing session uses a foreground notification so it can continue after the app is swiped from Recents; Force stop and OEM process killing can still stop it. A JavaScript-capable headless browser, screenshots and DevTools console capture are not implemented yet.")
        Text("Output")
        Text(output.ifBlank { "Your Linux command output will appear here." })
      }
    },
    confirmButton = {
      Button(onClick = onDismiss) { Text("Close") }
    },
  )
}
