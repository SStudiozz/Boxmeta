package com.google.ai.edge.gallery.customtasks.agentchat

import android.content.Context
import android.net.Uri
import android.system.Os
import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * App-private ARM64 Alpine userspace driven by Android PRoot.
 *
 * This is a Linux userspace, not a virtual machine or a kernel security boundary:
 * processes still run under Boxmeta's Android app UID. No Android storage, app
 * directories, /proc, or /sys are bind-mounted into the guest.
 */
internal object LinuxSandboxManager {
  private const val ALPINE_VERSION = "3.25.1"
  private const val BASE_URL =
    "https://dl-cdn.alpinelinux.org/alpine/v3.25/releases/aarch64/"
  private const val ARCHIVE_NAME = "alpine-minirootfs-$ALPINE_VERSION-aarch64.tar.gz"
  private const val MAX_DOWNLOAD_BYTES = 16L * 1024L * 1024L
  private const val MAX_ROOTFS_BYTES = 96L * 1024L * 1024L
  private const val MAX_OUTPUT_CHARS = 32 * 1024
  private const val MAX_COMMAND_CHARS = 4096
  private const val COMMAND_TIMEOUT_SECONDS = 120L
  private const val SHELL_EOF = "\u0000BOXMETA_SHELL_EOF"
  private data class ShellSession(
    val process: Process,
    val writer: BufferedWriter,
    val output: ArrayBlockingQueue<String>,
  )
  private val commandLock = Any()
  @Volatile private var shellSession: ShellSession? = null

  private fun base(context: Context) = File(context.noBackupFilesDir, "agent-linux")
  private fun rootFs(context: Context) = File(base(context), "rootfs")

  private fun workspace(context: Context) = File(base(context), "workspace-selected")
  private const val WORKSPACE_PREFS = "agent_linux_workspace"
  private const val WORKSPACE_TREE_KEY = "tree_uri"

  fun workspaceName(context: Context): String {
    val uri = workspaceTreeUri(context) ?: return "Private Boxmeta storage"
    return DocumentFile.fromTreeUri(context, uri)?.name ?: "Selected folder"
  }

  private fun workspaceTreeUri(context: Context): Uri? =
    context.getSharedPreferences(WORKSPACE_PREFS, Context.MODE_PRIVATE)
      .getString(WORKSPACE_TREE_KEY, null)?.let(Uri::parse)

  suspend fun selectWorkspaceFolder(context: Context, uri: Uri): String =
    withContext(Dispatchers.IO) {
      val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
      context.contentResolver.takePersistableUriPermission(uri, flags)
      val tree = DocumentFile.fromTreeUri(context, uri)
        ?: error("Android did not provide access to the selected folder.")
      check(tree.isDirectory && tree.canRead() && tree.canWrite()) {
        "The selected folder does not grant read and write access."
      }
      check(context.getSharedPreferences(WORKSPACE_PREFS, Context.MODE_PRIVATE)
        .edit().putString(WORKSPACE_TREE_KEY, uri.toString()).commit()) {
        "Could not save the selected workspace folder."
      }
      synchronized(commandLock) { closeShellLocked() }
      val local = workspace(context)
      if (local.exists()) {
        check(deleteTreeWithoutFollowingLinks(local)) {
          "Cannot switch workspace folders because the previous workspace mirror could not be cleared."
        }
      }
      check(local.mkdirs()) { "Cannot create the Linux workspace mirror." }
      syncWorkspaceFromTree(context)
      "Workspace folder: ${tree.name ?: "Selected folder"}. Android folder permission saved."
    }

  private fun syncWorkspaceFromTree(context: Context) {
    val tree = workspaceTreeUri(context)?.let { DocumentFile.fromTreeUri(context, it) } ?: return
    check(tree.canRead()) { "Workspace folder permission was revoked. Choose the folder again." }
    val local = workspace(context)
    check(local.exists() || local.mkdirs()) { "Cannot create the Linux workspace mirror." }
    var entries = 0
    fun copyDirectory(source: DocumentFile, destination: File) {
      val sourceChildren = source.listFiles()
      val sourceNames = sourceChildren.mapNotNull { it.name }.toSet()
      destination.listFiles()?.forEach { existing ->
        if (existing.name !in sourceNames) {
          check(deleteTreeWithoutFollowingLinks(existing)) {
            "Cannot remove deleted local workspace item ${existing.name}."
          }
        }
      }
      for (child in sourceChildren) {
        entries++
        check(entries <= 5000) { "Workspace folder contains more than 5,000 entries." }
        val name = child.name ?: continue
        if (name == "." || name == ".." || name.contains('/') || name.contains('\\')) continue
        val target = File(destination, name)
        check(target.canonicalFile.toPath().startsWith(local.canonicalFile.toPath())) {
          "Workspace entry escaped the selected folder."
        }
        if (child.isDirectory) {
          if (target.exists() && !target.isDirectory) {
            check(target.delete()) { "Cannot replace workspace file $name with a folder." }
          }
          check(target.exists() || target.mkdirs()) { "Cannot create workspace directory $name." }
          copyDirectory(child, target)
        } else if (child.isFile) {
          if (target.exists() && target.isDirectory) deleteTreeWithoutFollowingLinks(target)
          context.contentResolver.openInputStream(child.uri)?.use { input ->
            FileOutputStream(target).use { output -> input.copyTo(output) }
          } ?: error("Cannot read workspace file $name.")
        }
      }
    }
    copyDirectory(tree, local)
  }

  private fun syncWorkspaceToTree(context: Context) {
    val tree = workspaceTreeUri(context)?.let { DocumentFile.fromTreeUri(context, it) } ?: return
    check(tree.canWrite()) { "Workspace folder permission was revoked. Choose the folder again." }
    val local = workspace(context)
    var entries = 0
    fun copyDirectory(source: File, destination: DocumentFile) {
      // The tree was imported immediately before the command. Remove only entries
      // that have since disappeared from the local mirror, so Linux rm/mv operations
      // are reflected in the user-selected folder.
      destination.listFiles().forEach { existing ->
        val existingName = existing.name ?: return@forEach
        if (!File(source, existingName).exists()) {
          check(existing.delete()) { "Cannot remove deleted workspace item $existingName." }
        }
      }
      source.listFiles()?.forEach { file ->
        entries++
        check(entries <= 5000) { "Linux workspace contains more than 5,000 entries." }
        if (Files.isSymbolicLink(file.toPath())) return@forEach
        val name = file.name
        if (name == "." || name == ".." || name.contains('/') || name.contains('\\')) return@forEach
        if (file.isDirectory) {
          var target = destination.findFile(name)
          if (target != null && !target.isDirectory) {
            check(target.delete()) { "Cannot replace workspace item $name." }
            target = null
          }
          val child = target ?: destination.createDirectory(name)
            ?: error("Cannot create folder $name in the selected workspace.")
          copyDirectory(file, child)
        } else if (file.isFile) {
          var target = destination.findFile(name)
          if (target != null) {
            check(target.delete()) { "Cannot update workspace file $name." }
          }
          val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
          val outputFile = destination.createFile(mime, name)
            ?: error("Cannot create workspace file $name.")
          context.contentResolver.openOutputStream(outputFile.uri, "wt")?.use { output ->
            FileInputStream(file).use { input -> input.copyTo(output) }
          } ?: error("Cannot write workspace file $name.")
        }
      }
    }
    if (local.isDirectory) copyDirectory(local, tree)
  }
  private fun proot(context: Context) =
    File(context.applicationInfo.nativeLibraryDir, "libproot-userland.so")

  fun isInstalled(context: Context): Boolean {
    val root = rootFs(context)
    return File(root, ".boxmeta-alpine-version").isFile &&
      File(root, "bin/sh").canExecute() &&
      File(root, "sbin/apk").canExecute() &&
      proot(context).canExecute() &&
      File(context.applicationInfo.nativeLibraryDir, "libproot-loader.so").isFile
  }

  suspend fun install(context: Context): String = withContext(Dispatchers.IO) {
    require(android.os.Process.is64Bit() &&
      android.os.Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a") {
      "The Agent Linux workspace requires an ARM64 Android device."
    }
    check(proot(context).isFile &&
      File(context.applicationInfo.nativeLibraryDir, "libproot-loader.so").isFile) {
      "The bundled ARM64 PRoot runtime is missing. Reinstall the Boxmeta build."
    }
    if (isInstalled(context)) {
      return@withContext "Alpine Linux $ALPINE_VERSION is already installed."
    }

    val home = base(context)
    check(home.exists() || home.mkdirs()) { "Cannot create the private Linux data directory." }
    val archive = File(home, "$ARCHIVE_NAME.part")
    val staging = File(home, "rootfs.installing")
    val destination = rootFs(context)
    archive.delete()
    deleteTreeWithoutFollowingLinks(staging)

    try {
      val checksumText = downloadText("$BASE_URL$ARCHIVE_NAME.sha256", 4096)
      val expectedHash = Regex("(?i)\\b([0-9a-f]{64})\\b")
        .find(checksumText)?.groupValues?.get(1)?.lowercase()
        ?: error("The Alpine checksum file did not contain a SHA-256 digest.")

      downloadFile("$BASE_URL$ARCHIVE_NAME", archive, MAX_DOWNLOAD_BYTES)
      check(sha256(archive) == expectedHash) {
        "Alpine root filesystem checksum verification failed."
      }

      check(staging.mkdirs()) { "Cannot create the temporary Linux root filesystem." }
      extractTarGzipSafely(archive, staging, MAX_ROOTFS_BYTES)
      check(File(staging, "bin/sh").isFile) { "The Alpine archive does not contain /bin/sh." }
      check(File(staging, "sbin/apk").exists()) { "The Alpine archive does not contain apk." }

      listOf("workspace", "root", "tmp", "dev").forEach { File(staging, it).mkdirs() }
      listOf("null", "zero", "random", "urandom").forEach {
        val node = File(staging, "dev/$it")
        if (!node.exists()) node.createNewFile()
      }
      val resolv = File(staging, "etc/resolv.conf")
      resolv.parentFile?.mkdirs()
      // Never let an Alpine resolver symlink resolve against Android's host root.
      if (Files.isSymbolicLink(resolv.toPath())) Files.deleteIfExists(resolv.toPath())
      if (!resolv.isFile || resolv.length() == 0L) {
        resolv.writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
      }
      File(staging, ".boxmeta-alpine-version").writeText(ALPINE_VERSION)

      check(directoryBytesWithoutFollowingLinks(staging) <= MAX_ROOTFS_BYTES) {
        "The extracted Alpine root filesystem exceeds the 96 MiB bootstrap limit."
      }
      if (destination.exists()) {
        check(deleteTreeWithoutFollowingLinks(destination)) {
          "Cannot replace the previous incomplete Linux workspace."
        }
      }
      check(staging.renameTo(destination)) { "Cannot activate the installed Linux workspace." }
      "Alpine Linux $ALPINE_VERSION installed. The persistent working directory is /workspace."
    } finally {
      archive.delete()
      if (staging.exists()) deleteTreeWithoutFollowingLinks(staging)
    }
  }

  fun runCommand(context: Context, command: String): String {
    val trimmed = command.trim()
    require(trimmed.isNotEmpty()) { "Enter a Linux command first." }
    require(trimmed.length <= MAX_COMMAND_CHARS) {
      "Commands are limited to $MAX_COMMAND_CHARS characters."
    }
    require(!trimmed.contains('\u0000')) { "The command contains an invalid NUL character." }
    check(isInstalled(context)) {
      "Linux is not installed. Open the Linux workspace in Agent mode and install Alpine first."
    }

    synchronized(commandLock) {
      val localWorkspace = workspace(context)
      check(localWorkspace.exists() || localWorkspace.mkdirs()) {
        "Cannot create the Linux workspace directory."
      }
      syncWorkspaceFromTree(context)
      var session = shellSession
      if (session == null || !session.process.isAlive) {
        closeShellLocked()
        session = startShell(context)
        shellSession = session
      }
      val active = checkNotNull(session)
      val marker = "__BOXMETA_DONE_" + UUID.randomUUID().toString().replace("-", "") + ":"
      val markerPrefix = "\n" + marker
      try {
        // A single persistent /bin/sh keeps cwd, exports, shell variables and functions
        // across approved commands, like a small command-line session.
        active.writer.write(trimmed)
        active.writer.newLine()
        active.writer.write("status=\u0024?")
        active.writer.newLine()
        active.writer.write("pwd > /workspace/.boxmeta-cwd")
        active.writer.newLine()
        active.writer.write("printf '\\n" + marker + "%s\\n' \"\u0024status\"")
        active.writer.newLine()
        active.writer.flush()
      } catch (error: Exception) {
        closeShellLocked()
        throw IllegalStateException("The Linux shell session stopped accepting commands.", error)
      }

      val output = StringBuilder()
      val pending = StringBuilder()
      var outputWasTruncated = false
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(COMMAND_TIMEOUT_SECONDS)
      while (true) {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0L) {
          closeShellLocked()
          runCatching { syncWorkspaceToTree(context) }
          return buildString {
            append("Stopped: command exceeded 120 seconds. The shell session was restarted.\n")
            append(output)
            if (outputWasTruncated) append("\n[Output truncated at 32 KiB.]")
          }
        }

        val chunk = active.output.poll(remaining, TimeUnit.NANOSECONDS)
        if (chunk == null) {
          closeShellLocked()
          return "Stopped: command exceeded 120 seconds. The shell session was restarted.\n" + output
        }
        if (chunk == SHELL_EOF) {
          appendBounded(output, pending.toString()).also { outputWasTruncated = outputWasTruncated || it }
          closeShellLocked()
          runCatching { syncWorkspaceToTree(context) }
          return buildString {
            append("The Linux shell exited before returning a command status.\n")
            append(output)
            if (outputWasTruncated) append("\n[Output truncated at 32 KiB.]")
          }
        }

        pending.append(chunk)
        val markerAt = pending.indexOf(markerPrefix)
        if (markerAt >= 0) {
          val statusStart = markerAt + markerPrefix.length
          val statusEnd = pending.indexOf("\n", statusStart)
          if (statusEnd >= 0) {
            outputWasTruncated = appendBounded(output, pending.substring(0, markerAt)) || outputWasTruncated
            val exitCode = pending.substring(statusStart, statusEnd).trim().toIntOrNull()
            syncWorkspaceToTree(context)
            return buildString {
              append("Exit code: ").append(exitCode ?: -1).append('\n')
              append(output)
              if (outputWasTruncated) append("\n[Output truncated at 32 KiB.]")
            }
          }
        } else {
          // Retain only enough tail bytes to detect a marker split across reader chunks.
          val safeLength = (pending.length - markerPrefix.length + 1).coerceAtLeast(0)
          if (safeLength > 0) {
            outputWasTruncated = appendBounded(output, pending.substring(0, safeLength)) || outputWasTruncated
            pending.delete(0, safeLength)
          }
        }
      }
    }
  }

  private fun startShell(context: Context): ShellSession {
    val guest = rootFs(context)
    val dollar = '$'
    val initScript = listOf(
      "saved_dir=" + dollar + "(cat /workspace/.boxmeta-cwd 2>/dev/null || printf /workspace)",
      "case \"" + dollar + "saved_dir\" in /*) ;; *) saved_dir=/workspace ;; esac",
      "cd \"" + dollar + "saved_dir\" 2>/dev/null || cd /workspace",
      "exec /bin/sh",
    ).joinToString("\n")
    val builder = ProcessBuilder(
      proot(context).absolutePath,
      "-0",
      "-r", guest.absolutePath,
      "-b", "/dev/null:/dev/null",
      "-b", "/dev/zero:/dev/zero",
      "-b", "/dev/random:/dev/random",
      "-b", "/dev/urandom:/dev/urandom",
      "-b", workspace(context).absolutePath + ":/workspace",
      "-w", "/workspace",
      "/bin/sh", "-c", initScript,
    )
    builder.directory(guest)
    builder.redirectErrorStream(true)
    builder.environment().apply {
      put("HOME", "/root")
      put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
      put("TERM", "xterm-256color")
      put("LANG", "C.UTF-8")
      put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir)
    }
    val process = builder.start()
    val queue = ArrayBlockingQueue<String>(16)
    val writer = BufferedWriter(java.io.OutputStreamWriter(process.outputStream, Charsets.UTF_8))
    val reader = Thread({
      try {
        InputStreamReader(process.inputStream, Charsets.UTF_8).use { input ->
          val buffer = CharArray(2048)
          while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            queue.put(String(buffer, 0, count))
          }
        }
      } catch (_: Exception) {
        // EOF is delivered below; the command waiter owns reporting the failure.
      } finally {
        runCatching { queue.put(SHELL_EOF) }
      }
    }, "BoxLinuxShellOutput").apply {
      isDaemon = true
      start()
    }
    return ShellSession(process = process, writer = writer, output = queue)
  }

  private fun closeShellLocked() {
    val session = shellSession ?: return
    shellSession = null
    runCatching { session.writer.close() }
    if (session.process.isAlive) session.process.destroyForcibly()
  }

  private fun appendBounded(target: StringBuilder, value: String): Boolean {
    val remaining = MAX_OUTPUT_CHARS - target.length
    if (remaining <= 0) return value.isNotEmpty()
    target.append(value.take(remaining))
    return value.length > remaining
  }

  private fun downloadText(url: String, maxBytes: Int): String {
    val connection = openConnection(url)
    try {
      check(connection.responseCode == HttpURLConnection.HTTP_OK) {
        "Download failed (" + connection.responseCode + ") while retrieving the Alpine checksum."
      }
      val bytes = connection.inputStream.use { input ->
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        var total = 0
        while (true) {
          val count = input.read(buffer)
          if (count < 0) break
          total += count
          check(total <= maxBytes) { "Alpine checksum response is unexpectedly large." }
          output.write(buffer, 0, count)
        }
        output.toByteArray()
      }
      return String(bytes, Charsets.UTF_8)
    } finally {
      connection.disconnect()
    }
  }

  private fun downloadFile(url: String, destination: File, maxBytes: Long) {
    val connection = openConnection(url)
    try {
      check(connection.responseCode == HttpURLConnection.HTTP_OK) {
        "Alpine download failed (" + connection.responseCode + ")."
      }
      val declaredLength = connection.contentLengthLong
      check(declaredLength <= 0L || declaredLength <= maxBytes) {
        "The Alpine download exceeds the 16 MiB archive limit."
      }
      connection.inputStream.use { input ->
        java.io.BufferedOutputStream(FileOutputStream(destination)).use { output ->
          val buffer = ByteArray(16 * 1024)
          var total = 0L
          while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            check(total <= maxBytes) { "The Alpine download exceeds the 16 MiB archive limit." }
            output.write(buffer, 0, count)
          }
        }
      }
    } finally {
      connection.disconnect()
    }
  }

  private fun openConnection(url: String): HttpURLConnection {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 20_000
    connection.readTimeout = 30_000
    connection.instanceFollowRedirects = true
    connection.setRequestProperty("User-Agent", "Boxmeta-Agent-Linux/1.0")
    return connection
  }

  private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    FileInputStream(file).use { input ->
      val buffer = ByteArray(32 * 1024)
      while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  /** Streaming ustar/PAX extraction with path and symlink traversal checks. */
  private fun extractTarGzipSafely(archive: File, destination: File, maxBytes: Long) {
    val root = destination.toPath().toRealPath()
    var totalBytes = 0L
    var entryCount = 0
    var longPath: String? = null
    var longLink: String? = null
    var paxPath: String? = null
    var paxLink: String? = null

    GZIPInputStream(BufferedInputStream(FileInputStream(archive))).use { input ->
      val header = ByteArray(512)
      while (readBlock(input, header)) {
        if (header.all { it == 0.toByte() }) break
        entryCount++
        check(entryCount <= 30_000) { "The Alpine archive contains too many entries." }

        val headerName = tarString(header, 0, 100)
        val prefix = tarString(header, 345, 155)
        val baseName = if (prefix.isNotEmpty()) "$prefix/$headerName" else headerName
        val rawSize = tarOctal(header, 124, 12)
        val type = header[156].toInt().toChar()
        val rawLink = tarString(header, 157, 100)

        if (type == 'L' || type == 'K' || type == 'x' || type == 'g') {
          val metadata = readSmallPayload(input, rawSize, 64 * 1024)
          skipPadding(input, rawSize)
          when (type) {
            'L' -> longPath = String(metadata, Charsets.UTF_8).trimEnd('\u0000', '\n')
            'K' -> longLink = String(metadata, Charsets.UTF_8).trimEnd('\u0000', '\n')
            'x', 'g' -> {
              val pax = parsePax(String(metadata, Charsets.UTF_8))
              paxPath = pax["path"] ?: paxPath
              paxLink = pax["linkpath"] ?: paxLink
            }
          }
          continue
        }

        val entryName = paxPath ?: longPath ?: baseName
        val linkName = paxLink ?: longLink ?: rawLink
        paxPath = null
        paxLink = null
        longPath = null
        longLink = null
        check(rawSize >= 0L && rawSize <= maxBytes) { "Invalid Alpine tar entry size." }

        when (type) {
          '5' -> {
            val dir = safeDestination(root, entryName)
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(dir)
            applyMode(dir.toFile(), tarOctal(header, 100, 8), isDirectory = true)
            skipFully(input, rawSize)
          }
          '2' -> {
            val link = safeDestination(root, entryName)
            val parent = link.parent ?: root
            val realParent = parent.toRealPath()
            val target = Paths.get(linkName.replace('\\', '/'))
            // Absolute links in an Alpine tar refer to the guest root, not Android's
            // root. Re-express them as relative links so the host filesystem cannot
            // resolve them outside this app-private rootfs.
            val resolvedTarget = if (target.isAbsolute) {
              root.resolve(target.toString().trimStart('/')).normalize()
            } else {
              realParent.resolve(target).normalize()
            }
            require(resolvedTarget.startsWith(root)) {
              "The Alpine archive contains a symlink escaping its root filesystem."
            }
            Files.deleteIfExists(link)
            Os.symlink(realParent.relativize(resolvedTarget).toString(), link.toString())
            skipFully(input, rawSize)
          }
          '1' -> {
            val link = safeDestination(root, entryName)
            val sourceName = linkName.replace('\\', '/').trimStart('/')
            val source = safeDestination(root, sourceName)
            require(Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
              "The Alpine archive contains an invalid hard link."
            }
            Files.deleteIfExists(link)
            Files.createLink(link, source)
            skipFully(input, rawSize)
          }
          '0', '\u0000', '7' -> {
            totalBytes += rawSize
            check(totalBytes <= maxBytes) {
              "The extracted Alpine root filesystem exceeds the 96 MiB bootstrap limit."
            }
            val file = safeDestination(root, entryName)
            Files.deleteIfExists(file)
            FileOutputStream(file.toFile()).use { output ->
              copyExactly(input, output, rawSize)
            }
            applyMode(file.toFile(), tarOctal(header, 100, 8), isDirectory = false)
            skipPadding(input, rawSize)
          }
          else -> {
            // Device nodes and FIFOs are omitted; only the basic Android devices
            // are bind-mounted at runtime. No host directory or storage is mounted.
            skipFully(input, rawSize)
            skipPadding(input, rawSize)
          }
        }
      }
    }
  }

  private fun safeDestination(root: java.nio.file.Path, rawPath: String): java.nio.file.Path {
    require(!rawPath.startsWith("/") && !rawPath.startsWith("\\")) {
      "The Alpine archive contains an absolute path."
    }
    val relative = Paths.get(rawPath.replace('\\', '/')).normalize()
    require(!relative.isAbsolute && !relative.startsWith("..")) {
      "The Alpine archive contains an absolute or traversal path."
    }
    if (relative.toString().isEmpty()) return root
    val output = root.resolve(relative).normalize()
    require(output.startsWith(root)) { "The Alpine archive path escapes its root." }
    val parent = output.parent ?: root
    Files.createDirectories(parent)
    val realParent = parent.toRealPath()
    require(realParent.startsWith(root)) {
      "The Alpine archive contains a path through an escaping symlink."
    }
    return output
  }

  private fun applyMode(file: File, rawMode: Long, isDirectory: Boolean) {
    val requested = rawMode.toInt() and 0x1ff
    val mode = requested or if (isDirectory) 0x1c0 else 0x180
    runCatching { Os.chmod(file.absolutePath, mode) }
  }

  private fun parsePax(text: String): Map<String, String> {
    val result = mutableMapOf<String, String>()
    var offset = 0
    while (offset < text.length) {
      val space = text.indexOf(' ', offset)
      if (space < 0) break
      val recordLength = text.substring(offset, space).toIntOrNull() ?: break
      if (recordLength <= 0 || offset + recordLength > text.length) break
      val record = text.substring(space + 1, offset + recordLength).trimEnd('\n')
      val separator = record.indexOf('=')
      if (separator > 0) result[record.substring(0, separator)] = record.substring(separator + 1)
      offset += recordLength
    }
    return result
  }

  private fun tarString(header: ByteArray, offset: Int, length: Int): String {
    var end = offset
    while (end < offset + length && header[end] != 0.toByte()) end++
    return String(header, offset, end - offset, Charsets.UTF_8)
  }

  private fun tarOctal(header: ByteArray, offset: Int, length: Int): Long {
    val raw = tarString(header, offset, length).trim()
    if (raw.isEmpty()) return 0L
    return raw.trimStart('0').ifEmpty { "0" }.toLongOrNull(8)
      ?: error("The Alpine archive contains an invalid tar numeric field.")
  }

  private fun readBlock(input: InputStream, block: ByteArray): Boolean {
    var offset = 0
    while (offset < block.size) {
      val count = input.read(block, offset, block.size - offset)
      if (count < 0) {
        if (offset == 0) return false
        error("The Alpine archive ended in the middle of a tar header.")
      }
      offset += count
    }
    return true
  }

  private fun readSmallPayload(input: InputStream, size: Long, cap: Int): ByteArray {
    require(size <= cap.toLong()) { "An Alpine tar metadata record is too large." }
    val data = ByteArray(size.toInt())
    var offset = 0
    while (offset < data.size) {
      val count = input.read(data, offset, data.size - offset)
      if (count < 0) error("The Alpine archive ended in a metadata record.")
      offset += count
    }
    return data
  }

  private fun copyExactly(input: InputStream, output: FileOutputStream, size: Long) {
    val buffer = ByteArray(16 * 1024)
    var remaining = size
    while (remaining > 0L) {
      val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
      if (count < 0) error("The Alpine archive ended in a file.")
      output.write(buffer, 0, count)
      remaining -= count
    }
  }

  private fun skipFully(input: InputStream, size: Long) {
    var remaining = size
    val scratch = ByteArray(8192)
    while (remaining > 0L) {
      val skipped = input.skip(remaining)
      if (skipped > 0L) {
        remaining -= skipped
      } else {
        val read = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
        if (read < 0) error("The Alpine archive ended while skipping an entry.")
        remaining -= read
      }
    }
  }

  private fun skipPadding(input: InputStream, size: Long) {
    skipFully(input, (512L - (size % 512L)) % 512L)
  }

  private fun directoryBytesWithoutFollowingLinks(root: File): Long {
    var total = 0L
    Files.walkFileTree(root.toPath(), object : SimpleFileVisitor<java.nio.file.Path>() {
      override fun visitFile(file: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult {
        if (attrs.isRegularFile) total += attrs.size()
        return FileVisitResult.CONTINUE
      }
    })
    return total
  }

  private fun deleteTreeWithoutFollowingLinks(target: File): Boolean {
    if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
    return try {
      Files.walkFileTree(target.toPath(), object : SimpleFileVisitor<java.nio.file.Path>() {
        override fun visitFile(file: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult {
          Files.deleteIfExists(file)
          return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(
          dir: java.nio.file.Path,
          error: java.io.IOException?,
        ): FileVisitResult {
          if (error != null) throw error
          Files.deleteIfExists(dir)
          return FileVisitResult.CONTINUE
        }
      })
      true
    } catch (_: Exception) {
      false
    }
  }
}
