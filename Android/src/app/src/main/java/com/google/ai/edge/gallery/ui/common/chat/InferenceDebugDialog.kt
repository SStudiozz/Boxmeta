package com.google.ai.edge.gallery.ui.common.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

@Composable
fun InferenceDebugDialog(
  stats: InferenceDebugStats?,
  fallbackLatencyMs: Float = -1f,
  responseCharacters: Int = 0,
  onDismiss: () -> Unit,
  onCopy: (String) -> Unit,
) {
  val diagnostics = if (stats == null) {
    "Detailed TPS/token diagnostics were not captured for this response (for example, it may have been restored from saved history). The retained latency and character count are shown below."
  } else {
    buildString {
      appendLine("BOXMETA INFERENCE DIAGNOSTICS")
      appendLine("Model: ${stats.modelName}")
      appendLine("Runtime: ${stats.runtimeName}")
      appendLine("Accelerator: ${stats.accelerator}")
      appendLine("Prompt tokens (CCE tokenizer): ${stats.promptTokens}")
      appendLine("Output tokens (CCE tokenizer): ${stats.outputTokens}")
      appendLine("Time to first callback: ${stats.timeToFirstTokenMs} ms")
      appendLine("Prompt TPS (TTFT estimate): ${formatRate(stats.promptTokensPerSecond)}")
      appendLine("Generation TPS: ${formatRate(stats.generationTokensPerSecond)}")
      appendLine("Generation duration: ${stats.generationMs} ms")
      appendLine("Total inference duration: ${stats.totalInferenceMs} ms")
      appendLine("Preparation duration: ${stats.preparationMs} ms")
      appendLine("CCE compaction duration: ${stats.compactionMs} ms")
      appendLine("Measured at: ${stats.measuredAtEpochMs}")
      appendLine("Note: token counts use the CCE tokenizer; prompt TPS is estimated from time-to-first-callback.")
    }
  }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Inference diagnostics") },
    text = {
      if (stats == null) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(diagnostics, style = MaterialTheme.typography.bodyMedium)
          DiagnosticRow(
            "Recorded response latency",
            if (fallbackLatencyMs >= 0f) "${fallbackLatencyMs.toLong()} ms" else "Unavailable",
          )
          DiagnosticRow("Response characters", formatCount(responseCharacters))
        }
      } else {
        Column(
          modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          DiagnosticRow("Model", stats.modelName)
          DiagnosticRow("Runtime", stats.runtimeName)
          DiagnosticRow("Accelerator", stats.accelerator)
          DiagnosticRow("Prompt tokens", formatCount(stats.promptTokens))
          DiagnosticRow("Output tokens", formatCount(stats.outputTokens))
          DiagnosticRow("Time to first callback", "${stats.timeToFirstTokenMs} ms")
          DiagnosticRow("Prompt TPS · estimated", formatRate(stats.promptTokensPerSecond))
          DiagnosticRow("Generation TPS", formatRate(stats.generationTokensPerSecond))
          DiagnosticRow(
            "End-to-end TPS",
            formatRate(
              if (stats.totalInferenceMs > 0L && stats.outputTokens >= 0) {
                stats.outputTokens * 1000.0 / stats.totalInferenceMs
              } else 0.0
            ),
          )
          DiagnosticRow("Generation duration", "${stats.generationMs} ms")
          DiagnosticRow("Total inference", "${stats.totalInferenceMs} ms")
          DiagnosticRow("Preparation", "${stats.preparationMs} ms")
          DiagnosticRow("CCE compaction", "${stats.compactionMs} ms")
          DiagnosticRow("Input characters", formatCount(stats.inputCharacters))
          DiagnosticRow("Output characters", formatCount(stats.outputCharacters))
          DiagnosticRow("Device", stats.deviceName)
          DiagnosticRow("Android", stats.androidVersion)
          DiagnosticRow(
            "Available / total RAM",
            "${stats.availableRamMb} / ${stats.totalRamMb} MB",
          )
          Text(
            "Token counts use the CCE tokenizer. Prompt TPS is an estimate based on time to first callback, not a hardware prefill counter.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
    },
    confirmButton = {
      Row {
        if (stats != null) {
          TextButton(onClick = { onCopy(diagnostics) }) { Text("Copy diagnostics") }
        }
        TextButton(onClick = onDismiss) { Text("Close") }
      }
    },
  )
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    Text(value, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
  }
}

private fun formatCount(value: Int): String =
  if (value >= 0) String.format(Locale.US, "%,d", value) else "Unavailable"

private fun formatRate(value: Double): String =
  if (value.isFinite() && value > 0.0) String.format(Locale.US, "%.2f tok/s", value) else "Unavailable"
