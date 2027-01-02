package com.google.ai.edge.gallery.ui.common.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.ai.edge.gallery.customtasks.agentchat.LinuxSandboxManager
import com.google.ai.edge.gallery.ui.common.MarkdownText
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_TEXT_PREVIEW_BYTES = 1024 * 1024
private const val MAX_IMAGE_SIDE = 1600

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessageBodyArtifact(message: ChatMessageArtifact, modifier: Modifier = Modifier) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var showPreview by remember(message.relativePath) { mutableStateOf(false) }
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

  val saveLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.CreateDocument(message.mimeType.ifBlank { "application/octet-stream" }),
  ) { destination ->
    if (destination != null) {
      scope.launch {
        val result = runCatching {
          withContext(Dispatchers.IO) {
            val source = LinuxSandboxManager.workspaceArtifactFile(context, message.relativePath)
            val output = context.contentResolver.openOutputStream(destination)
              ?: error("Android could not open the selected destination.")
            output.use { stream ->
              source.inputStream().use { input -> input.copyTo(stream) }
            }
          }
        }
        Toast.makeText(
          context,
          if (result.isSuccess) "Saved " + message.fileName
          else "Save failed: " + (result.exceptionOrNull()?.message ?: "unknown error"),
          Toast.LENGTH_LONG,
        ).show()
      }
    }
  }

  Card(modifier = modifier.fillMaxWidth()) {
    Column(
      modifier = Modifier.fillMaxWidth(),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(message.fileName, style = MaterialTheme.typography.titleSmall)
        Text(
          message.extension.uppercase().ifBlank { "FILE" } + " · " + formatArtifactSize(message.sizeBytes),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (message.description.isNotBlank()) {
          Text(message.description, style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Button(onClick = { showPreview = true }) { Text("Preview") }
          OutlinedButton(onClick = { saveLauncher.launch(message.fileName) }) {
            Text("Save file")
          }
        }
      }
    }
  }

  if (showPreview) {
    ModalBottomSheet(
      onDismissRequest = { showPreview = false },
      sheetState = sheetState,
      modifier = Modifier.fillMaxHeight(0.94f),
    ) {
      Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(message.fileName, style = MaterialTheme.typography.titleMedium)
        ArtifactPreviewContent(message = message)
      }
    }
  }
}

private sealed class ArtifactPreviewState {
  object Loading : ArtifactPreviewState()
  data class ImagePreview(val bitmap: Bitmap) : ArtifactPreviewState()
  data class TextPreview(
    val content: String,
    val markdown: Boolean,
    val html: Boolean,
    val truncated: Boolean,
  ) : ArtifactPreviewState()
  data class PdfPreview(val bitmap: Bitmap, val page: Int, val pageCount: Int) : ArtifactPreviewState()
  data class Unavailable(val reason: String) : ArtifactPreviewState()
}

@Composable
private fun ArtifactPreviewContent(message: ChatMessageArtifact) {
  val context = LocalContext.current
  var pdfPage by remember(message.relativePath) { mutableIntStateOf(0) }
  val preview by produceState<ArtifactPreviewState>(
    initialValue = ArtifactPreviewState.Loading,
    message.relativePath,
    pdfPage,
  ) {
    value = withContext(Dispatchers.IO) {
      runCatching { loadArtifactPreview(context, message, pdfPage) }
        .getOrElse { ArtifactPreviewState.Unavailable(it.message ?: "Preview could not be loaded.") }
    }
  }

  when (val state = preview) {
    ArtifactPreviewState.Loading -> Text("Loading preview…")
    is ArtifactPreviewState.ImagePreview -> Image(
      bitmap = state.bitmap.asImageBitmap(),
      contentDescription = message.fileName,
      modifier = Modifier.fillMaxWidth().heightIn(max = 680.dp),
      contentScale = ContentScale.Fit,
    )
    is ArtifactPreviewState.TextPreview -> {
      if (state.html) {
        AndroidView(
          modifier = Modifier.fillMaxSize(),
          factory = { viewContext ->
            WebView(viewContext).apply {
              settings.javaScriptEnabled = false
              settings.allowFileAccess = false
              settings.allowContentAccess = false
              settings.blockNetworkLoads = true
              webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                  view: WebView,
                  url: String,
                ): Boolean = true
              }
              loadDataWithBaseURL(
                "https://boxmeta.invalid/",
                state.content,
                "text/html",
                "UTF-8",
                null,
              )
            }
          },
        )
      } else if (state.markdown) {
        SelectionContainer {
          Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            MarkdownText(text = state.content, modifier = Modifier.fillMaxWidth())
            if (state.truncated) {
              Text("Preview truncated at 1 MiB. Save the file for the complete document.")
            }
          }
        }
      } else {
        SelectionContainer {
          Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Text(
              state.content,
              modifier = Modifier.fillMaxWidth(),
              fontFamily = FontFamily.Monospace,
              style = MaterialTheme.typography.bodySmall,
            )
            if (state.truncated) {
              Text("Preview truncated at 1 MiB. Save the file for the complete document.")
            }
          }
        }
      }
    }
    is ArtifactPreviewState.PdfPreview -> {
      Text("Page " + (state.page + 1) + " of " + state.pageCount)
      Image(
        bitmap = state.bitmap.asImageBitmap(),
        contentDescription = message.fileName + " page " + (state.page + 1),
        modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp),
        contentScale = ContentScale.Fit,
      )
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
          onClick = { pdfPage = (state.page - 1).coerceAtLeast(0) },
          enabled = state.page > 0,
        ) { Text("Previous") }
        OutlinedButton(
          onClick = { pdfPage = (state.page + 1).coerceAtMost(state.pageCount - 1) },
          enabled = state.page < state.pageCount - 1,
        ) { Text("Next") }
      }
    }
    is ArtifactPreviewState.Unavailable -> Text(state.reason)
  }
}

private fun loadArtifactPreview(
  context: Context,
  message: ChatMessageArtifact,
  requestedPage: Int,
): ArtifactPreviewState {
  val file = LinuxSandboxManager.workspaceArtifactFile(context, message.relativePath)
  return when {
    message.extension in setOf("png", "jpg", "jpeg", "webp", "gif", "bmp") -> {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(file.absolutePath, bounds)
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
        ArtifactPreviewState.Unavailable("This image could not be decoded.")
      } else {
        var sample = 1
        while (bounds.outWidth / sample > MAX_IMAGE_SIDE || bounds.outHeight / sample > MAX_IMAGE_SIDE) {
          sample *= 2
        }
        val bitmap = BitmapFactory.decodeFile(
          file.absolutePath,
          BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
          },
        )
        if (bitmap == null) ArtifactPreviewState.Unavailable("This image could not be decoded.")
        else ArtifactPreviewState.ImagePreview(bitmap)
      }
    }
    message.extension == "pdf" -> {
      val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
      PdfRenderer(descriptor).use { renderer ->
        if (renderer.pageCount == 0) {
          ArtifactPreviewState.Unavailable("This PDF has no pages.")
        } else {
          val pageNumber = requestedPage.coerceIn(0, renderer.pageCount - 1)
          renderer.openPage(pageNumber).use { page ->
            val scale = minOf(
              MAX_IMAGE_SIDE.toFloat() / page.width.toFloat(),
              MAX_IMAGE_SIDE.toFloat() / page.height.toFloat(),
              1f,
            )
            val width = (page.width * scale).toInt().coerceAtLeast(1)
            val height = (page.height * scale).toInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            ArtifactPreviewState.PdfPreview(bitmap, pageNumber, renderer.pageCount)
          }
        }
      }
    }
    message.extension in setOf(
      "md", "markdown", "txt", "text", "json", "csv", "xml", "html", "htm",
      "py", "js", "ts", "kt", "java", "c", "cc", "cpp", "h", "hpp", "rs", "css", "svg",
      "yaml", "yml", "toml", "sh", "log", "sql", "gradle", "properties", "ini", "cfg",
    ) -> {
      val output = ByteArrayOutputStream()
      file.inputStream().use { input ->
        val buffer = ByteArray(8192)
        var remaining = MAX_TEXT_PREVIEW_BYTES
        while (remaining > 0) {
          val count = input.read(buffer, 0, minOf(buffer.size, remaining))
          if (count <= 0) break
          output.write(buffer, 0, count)
          remaining -= count
        }
      }
      val truncated = file.length() > output.size().toLong()
      val content = output.toByteArray().toString(Charsets.UTF_8)
      ArtifactPreviewState.TextPreview(
        content = content,
        markdown = message.extension in setOf("md", "markdown"),
        html = message.extension in setOf("html", "htm", "svg"),
        truncated = truncated,
      )
    }
    else -> ArtifactPreviewState.Unavailable(
      "In-app preview is unavailable for this file type. Use Save file to export the original.",
    )
  }
}

private fun formatArtifactSize(bytes: Long): String = when {
  bytes < 1024L -> bytes.toString() + " B"
  bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
  bytes < 1024L * 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
  else -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
}
