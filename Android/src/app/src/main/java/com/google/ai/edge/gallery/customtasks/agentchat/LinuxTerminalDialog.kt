package com.google.ai.edge.gallery.customtasks.agentchat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun LinuxTerminalDialog(
  installed: Boolean,
  busy: Boolean,
  status: String,
  output: String,
  workspaceName: String,
  onChooseWorkspace: () -> Unit,
  onInstall: () -> Unit,
  onRunCommand: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  var command by remember { mutableStateOf("") }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Agent Linux workspace") },
    text = {
      Column(
        modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp)
          .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Text("Alpine Linux ARM64 · persistent shell · private app storage · PRoot")
        Text(status)
        Text("Workspace folder: $workspaceName")
        Text("Choose a dedicated folder. Boxmeta receives read/write access to its contents; files sync into Linux before each command and back after it finishes.")
        Button(onClick = onChooseWorkspace, enabled = !busy) {
          Text("Choose workspace folder")
        }
        if (!installed) {
          Button(onClick = onInstall, enabled = !busy) {
            Text(if (busy) "Installing…" else "Install Alpine (about 4 MB download)")
          }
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
        Text("Output")
        Text(output.ifBlank { "Your Linux command output will appear here." })
      }
    },
    confirmButton = {
      Button(onClick = onDismiss) { Text("Close") }
    },
  )
}
