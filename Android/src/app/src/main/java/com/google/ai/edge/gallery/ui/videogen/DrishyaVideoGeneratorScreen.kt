package com.google.ai.edge.gallery.ui.videogen

import android.app.Activity
import android.util.Base64
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.ai.edge.gallery.ui.common.BaseGalleryWebViewClient
import com.google.ai.edge.gallery.ui.common.GalleryWebView
import com.google.gson.Gson
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope

private const val VIDEO_ASSET_URL = "https://appassets.androidplatform.net/assets/videogen/index.html"

/** Receives bounded base64 chunks from the local WebView and writes them to a temporary file. */
private class VideoExportJavascriptInterface(
  private val cacheDir: File,
  private val onExportReady: (File) -> Unit,
  private val onKeepScreenOn: (Boolean) -> Unit,
) {
  private var outputFile: File? = null
  private var output: FileOutputStream? = null
  private var errorMessage: String = ""

  @Synchronized
  @JavascriptInterface
  fun beginExport(requestedName: String): Boolean {
    return try {
      output?.close()
      require(requestedName.isNotBlank()) { "The export filename is empty." }
      val file = File.createTempFile("boxmeta-video-", ".webm", cacheDir)
      outputFile = file
      output = FileOutputStream(file, false)
      errorMessage = ""
      true
    } catch (error: Exception) {
      errorMessage = error.message ?: "Could not create the temporary video file."
      false
    }
  }

  @Synchronized
  @JavascriptInterface
  fun appendBase64(chunk: String): Boolean {
    return try {
      require(chunk.length <= 400_000) { "Export chunk is too large." }
      val stream = output ?: error("No export is open.")
      stream.write(Base64.decode(chunk, Base64.DEFAULT))
      true
    } catch (error: Exception) {
      errorMessage = error.message ?: "Could not write the video data."
      false
    }
  }

  @Synchronized
  @JavascriptInterface
  fun finishExport(): Boolean {
    return try {
      val stream = output ?: error("No export is open.")
      stream.flush()
      stream.fd.sync()
      stream.close()
      output = null
      val file = outputFile ?: error("The exported file is missing.")
      outputFile = null
      Handler(Looper.getMainLooper()).post { onExportReady(file) }
      true
    } catch (error: Exception) {
      errorMessage = error.message ?: "Could not finish the video export."
      runCatching { output?.close() }
      output = null
      false
    }
  }

  @JavascriptInterface
  fun setKeepScreenOn(keepAwake: Boolean) {
    Handler(Looper.getMainLooper()).post { onKeepScreenOn(keepAwake) }
  }

  @JavascriptInterface
  fun lastError(): String = synchronized(this) { errorMessage }
}

@Composable
fun DrishyaVideoGeneratorScreen(
  plan: VideoPromptPlan,
  onBack: () -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var exportFile by remember { mutableStateOf<File?>(null) }
  var exportMessage by remember { mutableStateOf("The generated WebM will be saved through Android's file picker.") }

  val saveLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.CreateDocument("video/webm"),
  ) { uri ->
    val file = exportFile
    exportFile = null
    if (uri == null || file == null) {
      file?.delete()
      exportMessage = "Export cancelled."
    } else {
      scope.launch {
        try {
          withContext(Dispatchers.IO) {
            context.contentResolver.openOutputStream(uri)?.use { output ->
              file.inputStream().use { input -> input.copyTo(output) }
            } ?: error("Android could not open the selected destination.")
          }
          exportMessage = "Video saved successfully."
        } catch (error: Exception) {
          exportMessage = "Could not save video: ${error.message ?: "unknown error"}"
        } finally {
          file.delete()
        }
      }
    }
  }

  LaunchedEffect(exportFile) {
    exportFile?.let { saveLauncher.launch(it.name) }
  }

  val scenesJson = remember(plan) {
    Gson().toJson(plan.scenes.map {
      mapOf("prompt" to it.prompt, "durationSeconds" to it.durationSeconds)
    })
  }
  val activity = context as? Activity
  DisposableEffect(activity) {
    onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
  }
  val exportBridge = remember(context.cacheDir, activity) {
    VideoExportJavascriptInterface(
      context.cacheDir,
      onExportReady = { file -> exportFile = file },
      onKeepScreenOn = { keepAwake ->
        if (keepAwake) activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
      },
    )
  }
  val webClient = remember(context, scenesJson) {
    object : BaseGalleryWebViewClient(context) {
      override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean {
        val url = request?.url ?: return true
        return url.host != "appassets.androidplatform.net" || url.path != "/assets/videogen/index.html"
      }

      override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        if (view != null && url?.startsWith(VIDEO_ASSET_URL) == true) {
          view.evaluateJavascript("window.setScenePlan($scenesJson)", null)
        }
      }
    }
  }

  Column(
    modifier = Modifier.fillMaxSize().padding(12.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Column(modifier = Modifier.weight(1f)) {
        Text("Drishya Tiny video generator", style = MaterialTheme.typography.titleLarge)
        Text(
          "${plan.scenes.size} chained segments · ${plan.requestedDurationSeconds}s requested",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      OutlinedButton(onClick = onBack) { Text("Back") }
    }
    Text(exportMessage, style = MaterialTheme.typography.bodySmall)
    GalleryWebView(
      modifier = Modifier.weight(1f).fillMaxWidth(),
      initialUrl = VIDEO_ASSET_URL,
      customWebViewClient = webClient,
      onWebViewCreated = { webView ->
        webView.addJavascriptInterface(exportBridge, "BoxmetaExport")
      },
    )
  }
}
