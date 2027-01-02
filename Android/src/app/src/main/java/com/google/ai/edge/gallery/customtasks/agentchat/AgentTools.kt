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
package com.google.ai.edge.gallery.customtasks.agentchat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import com.caverock.androidsvg.SVG
import java.io.ByteArrayOutputStream
import android.util.Log
import com.google.ai.edge.gallery.common.AgentAction
import com.google.ai.edge.gallery.common.AskInfoAgentAction
import com.google.ai.edge.gallery.common.CallJsAgentAction
import com.google.ai.edge.gallery.common.CallJsSkillResult
import com.google.ai.edge.gallery.common.CallJsSkillResultImage
import com.google.ai.edge.gallery.common.CallJsSkillResultWebview
import com.google.ai.edge.gallery.common.LOCAL_URL_BASE
import com.google.ai.edge.gallery.common.SkillProgressAgentAction
import com.google.ai.edge.gallery.common.RunLinuxCommandAgentAction
import com.google.ai.edge.litertlm.Tool
import com.google.ai.edge.litertlm.ToolParam
import com.google.ai.edge.litertlm.ToolSet
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private const val TAG = "AGAgentTools"

class AgentTools() : ToolSet {
  lateinit var context: Context
  lateinit var skillManagerViewModel: SkillManagerViewModel

  private val _actionChannel = Channel<AgentAction>(Channel.UNLIMITED)
  val actionChannel: ReceiveChannel<AgentAction> = _actionChannel
  var resultImageToShow: CallJsSkillResultImage? = null
  var resultWebviewToShow: CallJsSkillResultWebview? = null
  private val artifactLock = Any()
  private val pendingWorkspaceArtifacts = mutableListOf<AgentWorkspaceArtifact>()

  @Tool(
    description = "Attach a finished file from the private /workspace to the chat as a native file card. " +
      "Call after creating or modifying a deliverable and verifying that it exists. " +
      "Pass a path relative to /workspace, such as projects/output/report.md, or /workspace/... . " +
      "The user receives an in-app preview card and can save the original file to Android storage. " +
      "Call once for each final deliverable. Do not attach temporary files, secrets or files outside /workspace."
  )
  fun attachWorkspaceFile(
    @ToolParam(description = "Path to the finished file, relative to /workspace or under /workspace/.")
    path: String,
    @ToolParam(description = "A short explanation of what the file contains.")
    description: String,
  ): Map<String, String> {
    if (!::context.isInitialized || !LinuxSandboxManager.isInstalled(context)) {
      return mapOf("status" to "error", "error" to "The Agent Linux workspace is not installed.")
    }
    return try {
      val artifact = describeWorkspaceArtifact(context, path, description)
      synchronized(artifactLock) {
        pendingWorkspaceArtifacts.removeAll { it.relativePath == artifact.relativePath }
        pendingWorkspaceArtifacts.add(artifact)
      }
      mapOf(
        "status" to "attached",
        "file_name" to artifact.fileName,
        "workspace_path" to "/workspace/" + artifact.relativePath,
        "size_bytes" to artifact.sizeBytes.toString(),
        "message" to "Queued as a native chat attachment with preview and Save action."
      )
    } catch (error: Exception) {
      Log.w(TAG, "Could not attach workspace file", error)
      mapOf("status" to "error", "error" to (error.message ?: "Unable to attach this workspace file."))
    }
  }

  internal fun takeWorkspaceArtifacts(): List<AgentWorkspaceArtifact> =
    synchronized(artifactLock) {
      pendingWorkspaceArtifacts.toList().also { pendingWorkspaceArtifacts.clear() }
    }

  @Tool(
    description = "Read the contents of a text file explicitly attached as a workspace artifact in this chat. " +
      "Use the exact /workspace path from the artifact card or conversation context before editing a previously attached project file. " +
      "Read-only: does not execute the file. Restricted to regular text/source/SVG files inside /workspace; symlinks and binary files are rejected. " +
      "Content is capped at 32,000 characters."
  )
  fun readWorkspaceArtifact(
    @ToolParam(description = "Exact workspace-relative path from the attached file card, for example projects/output/game.js.")
    path: String,
  ): Map<String, String> {
    if (!::context.isInitialized || !LinuxSandboxManager.isInstalled(context)) {
      return mapOf("status" to "error", "error" to "The Agent Linux workspace is not installed.")
    }
    return try {
      val file = LinuxSandboxManager.workspaceArtifactFile(context, path)
      val textExtensions = setOf(
        "txt", "text", "md", "markdown", "json", "csv", "xml", "html", "htm",
        "py", "js", "mjs", "cjs", "ts", "tsx", "jsx", "kt", "kts", "java",
        "c", "cc", "cpp", "h", "hpp", "rs", "go", "swift", "css", "scss",
        "yaml", "yml", "toml", "sh", "log", "sql", "gradle", "properties",
        "ini", "cfg", "svg",
      )
      require(file.extension.lowercase() in textExtensions) {
        "This artifact is not a supported text file. Image/PDF/binary artifacts cannot be read as text."
      }
      require(file.length() in 1..(256L * 1024L)) {
        "Text artifact must be between 1 byte and 256 KiB. Use an approved Linux command for larger files."
      }
      val bytes = file.readBytes()
      require(bytes.none { it == 0.toByte() }) { "This appears to be a binary file, not UTF-8 text." }
      val decoded = bytes.toString(Charsets.UTF_8)
      val truncated = decoded.length > 32_000
      val content = if (truncated) {
        decoded.take(31_940) + "\n\n[Content truncated at 32,000 characters]"
      } else {
        decoded
      }
      mapOf(
        "status" to "read",
        "file_name" to file.name,
        "workspace_path" to "/workspace/" + path.trim().removePrefix("/workspace/"),
        "size_bytes" to file.length().toString(),
        "truncated" to truncated.toString(),
        "content" to content,
      )
    } catch (error: Exception) {
      Log.w(TAG, "Could not read workspace artifact", error)
      mapOf("status" to "error", "error" to (error.message ?: "Unable to read this workspace artifact."))
    }
  }

  /** Loads skill. */
  @Tool(description = "Loads a skill.")
  fun loadSkill(
    @ToolParam(description = "The name of the skill to load.") skillName: String
  ): Map<String, String> {
    return runBlocking(Dispatchers.Default) {
      val skills = skillManagerViewModel.getSelectedSkills()
      val skill = skills.find { it.name == skillName.trim() }
      val skillContent =
        if (skill != null) {
          "---\nname: ${skill.name}\ndescription: ${skill.description}\n---\n\n${skill.instructions}"
        } else {
          "Skill not found"
        }
      Log.d(TAG, "load skill. Skill content:\n$skillContent")
      if (skill != null) {
        _actionChannel.send(
          SkillProgressAgentAction(
            label = "Loading skill \"$skillName\"",
            inProgress = true,
            addItemTitle = "Load \"${skill.name}\"",
            addItemDescription = "Description: ${skill.description}",
            customData = skill,
          )
        )
      } else {
        _actionChannel.send(
          SkillProgressAgentAction(
            label = "Failed to load skill \"$skillName\"",
            inProgress = false,
          )
        )
      }

      mapOf("skill_name" to skillName, "skill_instructions" to skillContent)
    }
  }

  /** Call JS skill */
  @Tool(description = "Runs JS script")
  fun runJs(
    @ToolParam(description = "The name of skill") skillName: String,
    @ToolParam(description = "The script name to run. Use 'index.html' if not provided by user")
    scriptName: String,
    @ToolParam(
      description = "The data to pass to the script. Use empty string if not provided by user"
    )
    data: String,
  ): Map<String, Any> {
    return runBlocking(Dispatchers.Default) {
      Log.d(
        TAG,
        "runJS tool called with:" +
          "\n- skillName: ${skillName}\n- scriptName: ${scriptName}\n- data: ${data}\n",
      )

      val skills = skillManagerViewModel.getSelectedSkills()
      val skill = skills.find { it.name == skillName.trim() }

      if (skill == null) {
        _actionChannel.send(
          SkillProgressAgentAction(
            label = "Failed to call skill \"$scriptName\"",
            inProgress = false,
          )
        )
        return@runBlocking mapOf(
          "error" to "Skill \"${scriptName}\" not found",
          "status" to "failed",
        )
      }

      // Check secret. If a skill requires a secret and the secret is not provided, show error.
      var secret = ""
      if (skill.requireSecret) {
        val savedSecret =
          skillManagerViewModel.dataStoreRepository.readSecret(
            key = getSkillSecretKey(skillName = skillName)
          )
        if (savedSecret == null || savedSecret.isEmpty()) {
          val action =
            AskInfoAgentAction(
              dialogTitle = "Enter secret",
              fieldLabel =
                skill.requireSecretDescription.ifEmpty {
                  "The JS script needs a secret (API key / token) to proceed:"
                },
            )
          _actionChannel.send(action)
          secret = action.result.await()
          if (secret.isNotEmpty()) {
            skillManagerViewModel.dataStoreRepository.saveSecret(
              key = getSkillSecretKey(skillName = skillName),
              value = secret,
            )
            Log.d(TAG, "Got Secret from ask info dialog: ${secret.substring(0, 3)}")
          } else {
            Log.d(TAG, "The ask info dialog got cancelled. No secret.")
          }
        } else {
          secret = savedSecret
        }
      }

      // Get the url for the skill.
      val url =
        skillManagerViewModel.getJsSkillUrl(skillName = skillName, scriptName = scriptName)
          ?: return@runBlocking mapOf(
            "result" to "JS Skill URL not set properly or skill not found"
          )
      Log.d(TAG, "Calling JS script.\n- url: $url\n- data: $data")

      // Update progress.
      _actionChannel.send(
        SkillProgressAgentAction(
          label = "Calling JS script \"${skillName}/${scriptName}\"",
          inProgress = true,
          addItemTitle = "Call JS script: \"${skillName}/${scriptName}\"",
          addItemDescription = "- URL: ${url.replace(LOCAL_URL_BASE, "")}\n- Data: $data",
          customData = skill,
        )
      )

      // Actually run it and wait for the result.
      val action =
        CallJsAgentAction(url = url, data = data.trim().ifEmpty { "{}" }, secret = secret)
      _actionChannel.send(action)
      val result = action.result.await()

      // Try to parse result to CallJsSkillResult.
      val moshi: Moshi = Moshi.Builder().build()
      val jsonAdapter: JsonAdapter<CallJsSkillResult> =
        moshi.adapter(CallJsSkillResult::class.java).failOnUnknown()
      val resultJson = runCatching { jsonAdapter.fromJson(result) }.getOrNull()
      val error = resultJson?.error

      // Failed to parse. Treat its whole as a result string.
      if (
        resultJson == null ||
          (resultJson.result == null && resultJson.webview == null && resultJson.image == null)
      ) {
        mapOf("result" to result, "status" to "succeeded")
      }
      // Error case.
      else if (error != null) {
        mapOf("error" to error, "status" to "failed")
      }
      // Non-error cases.
      else {
        // Handle image and webview in result.
        val image = resultJson.image
        val webview = resultJson.webview
        if (image != null) {
          Log.d(TAG, "Got an image response.")
          resultImageToShow = image
        }
        if (webview != null) {
          Log.d(TAG, "Got an webview response.")
          val webviewUrl =
            skillManagerViewModel.getJsSkillWebviewUrl(
              skillName = skillName,
              url = webview.url ?: "",
            )
          Log.d(TAG, "Webview url: $webviewUrl")
          resultWebviewToShow = webview.copy(url = webviewUrl)
        }
        Log.d(TAG, "Result: ${resultJson.result}")
        mapOf("result" to (resultJson.result ?: ""), "status" to "succeeded")
      }
    }
  }

  @Tool(
    description =
      "Run an Android intent. It is used to interact with the app to perform certain actions."
  )
  fun runIntent(
    @ToolParam(description = "The intent to run.") intent: String,
    @ToolParam(
      description = "A JSON string containing the parameter values required for the intent."
    )
    parameters: String,
  ): Map<String, String> {
    return runBlocking(Dispatchers.Default) {
      Log.d(TAG, "Run intent. Intent: '$intent', parameters: '$parameters'")
      _actionChannel.send(
        SkillProgressAgentAction(
          label = "Executing intent \"$intent\"",
          inProgress = true,
          addItemTitle = "Execute intent \"$intent\"",
          addItemDescription = "Parameters: $parameters",
        )
      )
      if (IntentHandler.handleAction(context, intent, parameters)) {
        return@runBlocking mapOf(
          "action" to intent,
          "parameters" to parameters,
          "result" to "succeeded",
        )
      } else {
        return@runBlocking mapOf(
          "action" to intent,
          "parameters" to parameters,
          "result" to "failed",
        )
      }
    }
  }

  @Tool(
    description = "Create a self-contained, editable SVG illustration from the SVG markup you generate. " +
      "Use this for user requests to generate SVG images. Provide valid SVG XML with a viewBox; " +
      "use inline shapes, paths, text and gradients. External files, scripts, event handlers, " +
      "foreignObject and network references are rejected. The validated .svg is saved under the private workspace at " +
      "projects/generated-svg and queued as a native chat file card with preview and Save action."
  )
  fun createSvgArtifact(
    @ToolParam(description = "Filename without a path, using letters, numbers, hyphens or underscores.")
    filename: String,
    @ToolParam(description = "Complete self-contained SVG XML markup.")
    svgContent: String,
    @ToolParam(description = "Short description of the generated illustration.")
    description: String,
  ): Map<String, String> {
    if (!::context.isInitialized) {
      return mapOf("status" to "error", "error" to "Agent context has not been initialized.")
    }
    return try {
      validateGeneratedSvg(svgContent)
      val baseName = filename.trim().removeSuffix(".svg")
      require(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,59}").matches(baseName)) {
        "Filename must contain 1-60 letters, numbers, hyphens or underscores."
      }
      val relativePath = "projects/generated-svg/$baseName.svg"
      LinuxSandboxManager.writeWorkspaceFile(context, relativePath, svgContent.toByteArray(Charsets.UTF_8))
      val artifact = describeWorkspaceArtifact(
        context,
        relativePath,
        description.ifBlank { "Generated editable SVG illustration." },
      )
      synchronized(artifactLock) {
        pendingWorkspaceArtifacts.removeAll { it.relativePath == artifact.relativePath }
        pendingWorkspaceArtifacts.add(artifact)
      }
      mapOf(
        "status" to "attached",
        "file_name" to artifact.fileName,
        "workspace_path" to "/workspace/" + artifact.relativePath,
        "size_bytes" to artifact.sizeBytes.toString(),
        "message" to "Validated SVG saved and queued as a native chat attachment."
      )
    } catch (error: Exception) {
      Log.w(TAG, "Could not create SVG artifact", error)
      mapOf("status" to "error", "error" to (error.message ?: "SVG generation failed."))
    }
  }

  @Tool(
    description = "Convert an existing self-contained SVG in the private /workspace into a PNG image offline. " +
      "Use after createSvgArtifact when the user requests an image/raster export. " +
      "The original SVG is preserved; the PNG is separately attached with image preview and Save action. " +
      "Source paths must remain inside /workspace. Dimensions are limited to 2048x2048 and four megapixels."
  )
  fun convertSvgToPng(
    @ToolParam(description = "Workspace-relative path to the source .svg file, for example projects/generated-svg/illustration.svg.")
    sourcePath: String,
    @ToolParam(description = "Output filename without a path or extension, using letters, numbers, hyphens or underscores.")
    outputFilename: String,
    @ToolParam(description = "Output image width in pixels, from 1 to 2048.")
    width: Int,
    @ToolParam(description = "Output image height in pixels, from 1 to 2048.")
    height: Int,
    @ToolParam(description = "Short description of the converted PNG image.")
    description: String,
  ): Map<String, String> {
    if (!::context.isInitialized) {
      return mapOf("status" to "error", "error" to "Agent context has not been initialized.")
    }
    var bitmap: Bitmap? = null
    return try {
      require(sourcePath.trim().endsWith(".svg", ignoreCase = true)) {
        "The source file must have an .svg extension."
      }
      require(width in 1..2048 && height in 1..2048 && width.toLong() * height.toLong() <= 4_194_304L) {
        "PNG dimensions must be at most 2048x2048 and no more than 4 megapixels."
      }
      val baseName = outputFilename.trim().removeSuffix(".png")
      require(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,59}").matches(baseName)) {
        "Output filename must contain 1-60 letters, numbers, hyphens or underscores."
      }
      val sourceFile = LinuxSandboxManager.workspaceArtifactFile(context, sourcePath)
      require(sourceFile.length() in 1..(512L * 1024L)) {
        "The source SVG must be between 1 byte and 512 KiB."
      }
      val svgText = sourceFile.readText(Charsets.UTF_8)
      validateGeneratedSvg(svgText)

      val svg = SVG.getFromString(svgText)
      bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
      val picture = svg.renderToPicture(width, height)
      Canvas(bitmap!!).drawPicture(picture)
      val pngBytes = ByteArrayOutputStream().use { output ->
        check(bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, output)) {
          "Android could not encode the PNG image."
        }
        output.toByteArray()
      }
      val relativePath = "projects/generated-svg/$baseName.png"
      LinuxSandboxManager.writeWorkspaceFile(context, relativePath, pngBytes)
      val artifact = describeWorkspaceArtifact(
        context,
        relativePath,
        description.ifBlank { "PNG raster export of ${sourceFile.name}; the editable SVG is preserved." },
      )
      synchronized(artifactLock) {
        pendingWorkspaceArtifacts.removeAll { it.relativePath == artifact.relativePath }
        pendingWorkspaceArtifacts.add(artifact)
      }
      mapOf(
        "status" to "attached",
        "file_name" to artifact.fileName,
        "workspace_path" to "/workspace/" + artifact.relativePath,
        "size_bytes" to artifact.sizeBytes.toString(),
        "width" to width.toString(),
        "height" to height.toString(),
        "source_svg" to "/workspace/" + sourcePath.trim().removePrefix("/workspace/"),
        "message" to "PNG conversion completed offline. The original SVG remains editable.",
      )
    } catch (error: Exception) {
      Log.w(TAG, "Could not convert SVG to PNG", error)
      mapOf("status" to "error", "error" to (error.message ?: "SVG-to-PNG conversion failed."))
    } finally {
      bitmap?.recycle()
    }
  }

  private fun validateGeneratedSvg(source: String) {
    require(source.isNotBlank() && source.toByteArray(Charsets.UTF_8).size <= 512 * 1024) {
      "SVG content must be between 1 byte and 512 KiB."
    }
    val lower = source.lowercase()
    require(!lower.contains("<!doctype") && !lower.contains("<!entity")) {
      "SVG document types and custom entities are not allowed."
    }
    val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
      isNamespaceAware = true
      isXIncludeAware = false
      isExpandEntityReferences = false
      setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
      setFeature("http://xml.org/sax/features/external-general-entities", false)
      setFeature("http://xml.org/sax/features/external-parameter-entities", false)
      setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
    }
    val builder = factory.newDocumentBuilder().apply {
      setEntityResolver { _, _ -> org.xml.sax.InputSource(java.io.StringReader("")) }
    }
    val document = builder.parse(org.xml.sax.InputSource(java.io.StringReader(source)))
    val root = document.documentElement ?: error("SVG has no root element.")
    require(root.localName == "svg" || root.nodeName.substringAfter(':') == "svg") {
      "The document root must be an <svg> element."
    }
    val forbiddenElements = setOf("script", "foreignobject", "iframe", "object", "embed")
    val nodes = document.getElementsByTagName("*")
    for (index in 0 until nodes.length) {
      val element = nodes.item(index) as? org.w3c.dom.Element ?: continue
      val tag = (element.localName ?: element.tagName.substringAfter(':')).lowercase()
      require(tag !in forbiddenElements) { "SVG element <$tag> is not allowed." }
      val attributes = element.attributes
      for (attributeIndex in 0 until attributes.length) {
        val attribute = attributes.item(attributeIndex)
        val name = (attribute.localName ?: attribute.nodeName.substringAfter(':')).lowercase()
        val value = attribute.nodeValue.trim()
        require(!name.startsWith("on")) { "SVG event-handler attributes are not allowed." }
        if (name in setOf("href", "src")) {
          require(value.isEmpty() || value.startsWith("#")) {
            "SVG references must be local fragment references; external resources are blocked."
          }
        }
        require(!Regex("(?i)javascript:|data:|https?:|file:|@import|expression\\s*\\(").containsMatchIn(value)) {
          "SVG contains an unsafe resource or script expression."
        }
        val urlReferences = Regex("(?i)url\\(([^)]*)\\)").findAll(value)
        require(urlReferences.all { match ->
          match.groupValues[1].trim().trim('\'', '"').startsWith("#")
        }) { "SVG paint references must point to local fragment IDs." }
      }
    }
  }

  @Tool(
    description = "Read-only inspection of Boxmeta's actual Linux environment. " +
      "Call this before answering questions about your VM, Linux sandbox, installed tools, " +
      "workspace, CPU/RAM limits or headless browser. It reports facts from the device; " +
      "it does not install or start Linux or Chromium and does not require command approval. " +
      "Be truthful: this is a PRoot Alpine Linux userspace, not a virtual machine or separate kernel. " +
      "If Linux is not installed, say so and explain that the user must install it from the Agent Linux panel. " +
      "If installed, use linuxShell for further read-only exploration or project work; each shell command " +
      "still requires the user's approval."
  )
  fun linuxEnvironment(): Map<String, String> {
    if (!::context.isInitialized) {
      return mapOf("status" to "unavailable", "reason" to "Agent context has not been initialized.")
    }
    return try {
      mapOf("status" to "inspected") + LinuxSandboxManager.environmentStatus(context)
    } catch (error: Exception) {
      mapOf(
        "status" to "inspection_error",
        "reason" to (error.message ?: "Could not inspect Linux environment.")
      )
    }
  }

  /**
   * Executes a single approved Linux command inside the Agent-only Alpine userspace.
   * The Compose screen displays the full command and requires a tap before execution.
   */
  @Tool(
    description = "Runs one Linux shell command in Boxmeta's private Alpine workspace. " +
      "Every command requires the user's explicit approval in the app. " +
      "The workspace must first be installed from the Agent Linux terminal. " +
      "A persistent shell preserves the working directory and shell state across calls. " +
      "Use it for Python 3/pip, FFmpeg, Git, curl/wget, jq, Bash, file operations, " +
      "HTML retrieval and inspection, w3m text browsing, snapshots and project work. " +
      "When Chromium Headless Shell is installed, use 'boxmeta browser open URL' or " +
      "'boxmeta browser goto URL' for JavaScript-capable pages, then use browser " +
      "console, errors, performance, screenshot, html, evaluate and gpu commands through " +
      "the Chrome DevTools Protocol. Use 'boxmeta browser gpu' to verify the actual WebGL renderer " +
      "and 'boxmeta browser status' to inspect its selected CPU core and allowed CPU list. " +
      "Chromium uses SwiftShader software WebGL and " +
      "inherits the selected single-core CPU affinity. Manage persistent launch flags " +
      "with 'boxmeta browser flags list', 'flags add --value=--flag', " +
      "'flags remove --value=--flag' and 'flags reset'; custom flags are stored in " +
      "/workspace/.boxmeta/browser/flags.txt and apply after restart. You may select and add appropriate Chromium flags yourself when a task needs them: inspect current flags, measure baseline performance, add one compatible flag at a time, restart Chromium, re-measure, and keep only changes that improve the measured result without breaking page behavior. Remove regressions and explain each change. Never add flags that disable required safety, expose the DevTools port beyond loopback, change the managed profile, or override Boxmeta-managed renderer settings. The exact command still requires the user's approval in the UI. Do not override " +
      "Boxmeta-managed DevTools, profile, headless or no-sandbox flags. Browser " +
      "screenshots and exports are stored under /workspace/.boxmeta/browser; the browser uses its own configurable RAM, swap " +
      "and storage allowances. Read /workspace/README.md, AGENT_MEMORY.md and TOOLS.md " +
      "before project work; update AGENT_MEMORY.md with durable progress. Commands " +
      "operate inside /workspace and do not receive Android storage mounts. Each exact " +
      "command is shown for user approval. Do not claim the browser is installed until " +
      "'boxmeta browser status' confirms it."
  )
  fun linuxShell(
    @ToolParam(description = "The exact shell command to run, up to 4096 characters.") command: String,
  ): Map<String, String> {
    val requested = command.trim()
    if (requested.isEmpty() || requested.length > 4096 || requested.contains('\u0000')) {
      return mapOf("status" to "error", "error" to "Command must be 1-4096 characters and contain no NUL.")
    }
    if (!::context.isInitialized || !LinuxSandboxManager.isInstalled(context)) {
      return mapOf(
        "status" to "not_installed",
        "error" to "Open the Linux workspace in Agent mode and install Alpine before using linuxShell."
      )
    }
    return runBlocking(Dispatchers.Default) {
      val action = RunLinuxCommandAgentAction(command = requested)
      try {
        _actionChannel.send(action)
        val output = withTimeout(360_000L) { action.result.await() }
        if (output == "Command denied by the user.") {
          mapOf("status" to "denied", "command" to requested)
        } else {
          mapOf("status" to "completed", "command" to requested, "output" to output)
        }
      } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
        action.requestActive.set(false)
        action.result.complete("Command approval or execution timed out.")
        mapOf("status" to "timeout", "command" to requested)
      } catch (cancelled: CancellationException) {
        action.requestActive.set(false)
        throw cancelled
      } catch (error: Exception) {
        action.result.complete("Command failed: ${error.message ?: "unknown error"}")
        mapOf("status" to "error", "error" to (error.message ?: "Linux command failed."))
      }
    }
  }

  fun sendAgentAction(action: AgentAction) {
    runBlocking(Dispatchers.Default) { _actionChannel.send(action) }
  }
}

fun getSkillSecretKey(skillName: String): String {
  return "skill___${skillName}"
}
