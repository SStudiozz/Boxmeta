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
import java.util.concurrent.atomic.AtomicBoolean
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
  private const val COMMAND_TIMEOUT_SECONDS = 300L
  private const val MAX_WORKSPACE_BYTES = 5L * 1024L * 1024L * 1024L
  private const val RESOURCE_PREFS = "agent_linux_resources"
  private const val CPU_CORE_KEY = "cpu_core"
  private const val MEMORY_MIB_KEY = "memory_mib"
  private const val SWAP_MIB_KEY = "swap_mib"
  private const val BROWSER_RAM_MIB_KEY = "browser_ram_extra_mib"
  private const val BROWSER_SWAP_MIB_KEY = "browser_swap_extra_mib"
  private const val BROWSER_STORAGE_MIB_KEY = "browser_storage_limit_mib"
  private const val BROWSER_INSTALL_BYTES_KEY = "browser_install_bytes"
  private const val DEFAULT_MEMORY_MIB = 150
  private const val MIN_MEMORY_MIB = 32
  private const val MAX_MEMORY_MIB = 2048
  private const val DEFAULT_SWAP_MIB = 1200
  private const val MIN_SWAP_MIB = 0
  private const val MAX_SWAP_MIB = 4096
  private const val DEFAULT_BROWSER_RAM_EXTRA_MIB = 50
  private const val DEFAULT_BROWSER_SWAP_EXTRA_MIB = 30
  private const val DEFAULT_BROWSER_STORAGE_MIB = 1024
  private const val MAX_BROWSER_RAM_EXTRA_MIB = 2048
  private const val MAX_BROWSER_SWAP_EXTRA_MIB = 4096
  private const val MAX_BROWSER_STORAGE_MIB = 4096
  private const val TOOLS_VERSION = "alpine-$ALPINE_VERSION-box-tools-5"
  private const val SHELL_EOF = "\u0000BOXMETA_SHELL_EOF"
  private data class ShellSession(
    val process: Process,
    val writer: BufferedWriter,
    val output: ArrayBlockingQueue<String>,
    val cgroupDirectory: File? = null,
    val browserBudgetActive: AtomicBoolean = AtomicBoolean(false),
    val memoryExceeded: AtomicBoolean = AtomicBoolean(false),
  )
  private val commandLock = Any()
  @Volatile private var shellSession: ShellSession? = null
  @Volatile private var serviceContext: Context? = null

  private fun base(context: Context) = File(context.noBackupFilesDir, "agent-linux")
  private fun rootFs(context: Context) = File(base(context), "rootfs")

  private fun workspace(context: Context) = File(base(context), "workspace-selected")

  private fun validateWorkspaceCleanupTargets(context: Context, command: String) {
    val targets = workspaceCleanupTargets(command)
      ?: error("Workspace cleanup command is not permitted.")
    val root = workspace(context).canonicalFile.toPath()
    check(targets.all { isSafeWorkspaceCleanupTarget(root, it) }) {
      "Cleanup paths cannot traverse symbolic links or leave /workspace."
    }
  }

  /**
   * Resolve a regular file inside the mirrored /workspace only. Absolute /workspace paths and
   * relative paths are accepted; traversal and symlink components are rejected.
   */
  fun workspaceArtifactFile(context: Context, requestedPath: String): File =
    synchronized(commandLock) {
      val raw = requestedPath.trim().replace('\\', '/')
      require(raw.isNotEmpty() && !raw.contains('\u0000')) {
        "Provide a workspace-relative file path."
      }
      val relativeText = when {
        raw.startsWith("/workspace/") -> raw.removePrefix("/workspace/")
        else -> raw.removePrefix("./")
      }
      val relative = Paths.get(relativeText).normalize()
      require(!relative.isAbsolute && relative.toString().isNotBlank() &&
        !relative.startsWith("..")) {
        "The attachment path must stay inside /workspace."
      }
      val root = workspace(context).canonicalFile.toPath()
      check(Files.isDirectory(root)) { "The Linux workspace does not exist." }
      val target = root.resolve(relative).normalize()
      require(target.startsWith(root)) { "The attachment path escapes /workspace." }

      var current = root
      for (part in root.relativize(target)) {
        current = current.resolve(part)
        check(!Files.isSymbolicLink(current)) {
          "Attachments cannot follow symbolic links."
        }
      }
      val canonical = target.toFile().canonicalFile
      require(canonical.toPath().startsWith(root)) {
        "The attachment resolves outside /workspace."
      }
      check(Files.isRegularFile(canonical.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        "The requested attachment is not a regular file."
      }
      canonical
    }

  private const val WORKSPACE_PREFS = "agent_linux_workspace"
  private const val WORKSPACE_TREE_KEY = "tree_uri"

  private data class ProcessInfo(val parentPid: Int)
  private data class ProcessTreeUsage(val pids: List<Int>, val memoryBytes: Long)

  fun availableCpuCores(context: Context): List<Int> {
    val status = runCatching { File("/proc/self/status").readText() }.getOrNull().orEmpty()
    val allowed = status.lineSequence().firstOrNull { it.startsWith("Cpus_allowed_list:") }
      ?.substringAfter(':')?.trim()?.let(::parseCpuList).orEmpty()
    if (allowed.isNotEmpty()) return allowed.filter { it in 0..63 }
    val online = runCatching { File("/sys/devices/system/cpu/online").readText().trim() }
      .getOrNull()?.let(::parseCpuList).orEmpty()
    return online.filter { it in 0..63 }.ifEmpty {
      (0 until Runtime.getRuntime().availableProcessors().coerceAtMost(64)).toList()
    }
  }

  private fun parseCpuList(value: String): List<Int> =
    value.split(',').flatMap { part ->
      val range = part.trim().split('-')
      val first = range.firstOrNull()?.toIntOrNull() ?: return@flatMap emptyList()
      val last = range.getOrNull(1)?.toIntOrNull() ?: first
      if (last < first || last - first > 1024) emptyList() else (first..last).toList()
    }.distinct().sorted()

  private fun defaultCpuCore(context: Context): Int {
    val cores = availableCpuCores(context)
    return cores.maxByOrNull { core ->
      runCatching {
        File("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq")
          .readText().trim().toLongOrNull() ?: 0L
      }.getOrDefault(0L)
    } ?: 0
  }

  fun selectedCpuCore(context: Context): Int {
    val cores = availableCpuCores(context)
    val stored = context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE)
      .getInt(CPU_CORE_KEY, defaultCpuCore(context))
    return stored.takeIf { it in cores } ?: cores.firstOrNull() ?: 0
  }

  fun setSelectedCpuCore(context: Context, core: Int) {
    require(core in availableCpuCores(context)) { "CPU $core is not available to Boxmeta." }
    check(context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE)
      .edit().putInt(CPU_CORE_KEY, core).commit()) { "Could not save the selected CPU core." }
    synchronized(commandLock) { closeShellLocked() }
  }

  fun memoryLimitMiB(context: Context): Int =
    context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE)
      .getInt(MEMORY_MIB_KEY, DEFAULT_MEMORY_MIB).coerceIn(MIN_MEMORY_MIB, MAX_MEMORY_MIB)

  fun setMemoryLimitMiB(context: Context, memoryMiB: Int) {
    require(memoryMiB in MIN_MEMORY_MIB..MAX_MEMORY_MIB) {
      "RAM limit must be between $MIN_MEMORY_MIB and $MAX_MEMORY_MIB MiB."
    }
    check(context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE)
      .edit().putInt(MEMORY_MIB_KEY, memoryMiB).commit()) { "Could not save the Linux RAM limit." }
    synchronized(commandLock) { closeShellLocked() }
  }


  fun swapLimitMiB(context: Context): Int =
    context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE)
      .getInt(SWAP_MIB_KEY, DEFAULT_SWAP_MIB).coerceIn(MIN_SWAP_MIB, MAX_SWAP_MIB)

  fun setSwapLimitMiB(context: Context, swapMiB: Int) {
    require(swapMiB in MIN_SWAP_MIB..MAX_SWAP_MIB) {
      "Swap limit must be between $MIN_SWAP_MIB and $MAX_SWAP_MIB MiB."
    }
    check(context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE)
      .edit().putInt(SWAP_MIB_KEY, swapMiB).commit()) { "Could not save the Linux swap limit." }
    synchronized(commandLock) { closeShellLocked() }
  }

  fun browserRamExtraMiB(context: Context): Int =
    context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE)
      .getInt(BROWSER_RAM_MIB_KEY, DEFAULT_BROWSER_RAM_EXTRA_MIB).coerceIn(32, MAX_BROWSER_RAM_EXTRA_MIB)

  fun browserSwapExtraMiB(context: Context): Int =
    context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE)
      .getInt(BROWSER_SWAP_MIB_KEY, DEFAULT_BROWSER_SWAP_EXTRA_MIB).coerceIn(0, MAX_BROWSER_SWAP_EXTRA_MIB)

  fun browserStorageLimitMiB(context: Context): Int =
    context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE)
      .getInt(BROWSER_STORAGE_MIB_KEY, DEFAULT_BROWSER_STORAGE_MIB).coerceIn(512, MAX_BROWSER_STORAGE_MIB)

  fun setBrowserBudgets(context: Context, ramMiB: Int, swapMiB: Int, storageMiB: Int) {
    require(ramMiB in 32..MAX_BROWSER_RAM_EXTRA_MIB) { "Browser extra RAM must be 32–2048 MiB." }
    require(swapMiB in 0..MAX_BROWSER_SWAP_EXTRA_MIB) { "Browser extra swap must be 0–4096 MiB." }
    require(storageMiB in 512..MAX_BROWSER_STORAGE_MIB) { "Browser storage budget must be 512–4096 MiB." }
    check(context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE).edit()
      .putInt(BROWSER_RAM_MIB_KEY, ramMiB)
      .putInt(BROWSER_SWAP_MIB_KEY, swapMiB)
      .putInt(BROWSER_STORAGE_MIB_KEY, storageMiB)
      .commit()) { "Could not save the headless browser budgets." }
    synchronized(commandLock) {
      shellSession?.let { session -> applySessionLimits(context, session, browserProcessPid(context) != null) }
    }
  }

  private fun browserDirectory(context: Context) = File(workspace(context), ".boxmeta/browser")
  private fun browserDataDirectory(context: Context) = File(base(context), "browser-data")
  private fun browserProfilePidFile(context: Context) = File(browserDirectory(context), "chromium.pid")

  private fun browserProcessPid(context: Context): Int? {
    val pid = runCatching { browserProfilePidFile(context).readText().trim().toIntOrNull() }.getOrNull() ?: return null
    if (pid <= 1) return null
    val commandLine = runCatching { File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8) }.getOrNull().orEmpty()
    if (!commandLine.contains("chromium-headless-shell")) return null
    return pid.takeIf { File("/proc/$pid").isDirectory }
  }

  private fun browserProfileBytes(context: Context): Long =
    directoryBytesWithoutFollowingLinks(browserDataDirectory(context)) +
      directoryBytesWithoutFollowingLinks(browserDirectory(context))

  private fun browserInstallBytes(context: Context): Long =
    context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE).getLong(BROWSER_INSTALL_BYTES_KEY, 0L).coerceAtLeast(0L)

  fun browserInstalled(context: Context): Boolean {
    val binary = File(rootFs(context), "usr/bin/chromium-headless-shell").canExecute()
    val pythonModules = listOf("python3.14", "python3.13", "python3.12").any {
      File(rootFs(context), "usr/lib/$it/site-packages/websockets").isDirectory
    }
    return binary && pythonModules
  }

  fun browserStorageUsedMiB(context: Context): Int =
    ((browserInstallBytes(context) + browserProfileBytes(context)) / (1024L * 1024L)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

  fun browserStatus(context: Context): String {
    val installed = browserInstalled(context)
    val running = browserProcessPid(context) != null
    return buildString {
      append(if (installed) "Chromium headless shell installed" else "Chromium headless shell not installed")
      append(if (running) " · running" else " · stopped")
      append(" · storage ").append(browserStorageUsedMiB(context)).append("/")
        .append(browserStorageLimitMiB(context)).append(" MiB")
    }
  }

  private fun copyBrowserController(context: Context) {
    val target = File(rootFs(context), "usr/local/bin/boxmeta-browser.py")
    check(target.parentFile?.exists() == true || target.parentFile?.mkdirs() == true) { "Cannot create the browser controller directory." }
    context.assets.open("boxmeta-browser.py").use { input -> FileOutputStream(target).use { output -> input.copyTo(output) } }
    target.setExecutable(true, false)
  }

  suspend fun installBrowser(context: Context): String = withContext(Dispatchers.IO) {
    check(isInstalled(context)) { "Install Alpine Linux and its built-in tools first." }
    val wasInstalled = browserInstalled(context)
    val storageLimit = browserStorageLimitMiB(context).toLong() * 1024L * 1024L
    check(base(context).usableSpace >= storageLimit + 128L * 1024L * 1024L) {
      "Not enough free app storage for the configured browser budget. Free up space or increase available storage."
    }
    copyBrowserController(context)
    val prefs = context.getSharedPreferences(RESOURCE_PREFS, Context.MODE_PRIVATE)
    val beforeBytes = directoryBytesWithoutFollowingLinks(rootFs(context))
    val command = "apk add --no-cache chromium-headless-shell py3-websockets"
    val result = runCommand(context, command)
    if (!result.startsWith("Exit code: 0")) {
      return@withContext "Headless browser installation failed. Check Alpine community repository and network.\n$result"
    }
    val afterBytes = directoryBytesWithoutFollowingLinks(rootFs(context))
    val previousInstallBytes = prefs.getLong(BROWSER_INSTALL_BYTES_KEY, 0L).coerceAtLeast(0L)
    val installDelta = maxOf((afterBytes - beforeBytes).coerceAtLeast(0L), previousInstallBytes)
    if (installDelta + browserProfileBytes(context) > storageLimit) {
      if (!wasInstalled) {
        runCatching { runCommand(context, "apk del chromium-headless-shell py3-websockets") }
        error("Chromium installation exceeded the configured browser storage budget and was rolled back.")
      }
      error("The installed browser and its current profile exceed the new storage budget. Increase the browser storage budget or clear old profile/cache data; the existing browser was kept installed.")
    }
    check(prefs.edit().putLong(BROWSER_INSTALL_BYTES_KEY, installDelta).commit()) {
      "Chromium installed, but browser storage accounting could not be saved."
    }
    val resourceFile = File(workspace(context), ".boxmeta/resource-limits")
    resourceFile.parentFile?.mkdirs()
    resourceFile.writeText(resourceDiagnostics(context))
    copyBrowserController(context)
    ensureBrowserInstructions(context)
    // The pre-install shell may carry a restrictive RLIMIT_AS. Restart it so
    // the next session detects Chromium and uses cgroup/PSS-RSS enforcement.
    synchronized(commandLock) { closeShellLocked() }
    "Chromium Headless Shell installed for ARM64. JavaScript, DevTools, console/errors, performance metrics and screenshots are ready. Installed footprint: ${installDelta / (1024L * 1024L)} MiB."
  }

  private fun ensureBrowserInstructions(context: Context) {
    val tools = File(workspace(context), "TOOLS.md")
    if (!tools.isFile) return
    val current = tools.readText()
    val additions = buildString {
      if (!current.contains("boxmeta browser open")) {
        append(
          "\n## Headless JavaScript browser (Chromium)\n" +
            "Install it from the Agent Linux panel. Commands: boxmeta browser status; boxmeta browser start; " +
            "boxmeta browser open https://example.com; boxmeta browser goto https://example.com --wait 3; " +
            "boxmeta browser screenshot; boxmeta browser screenshot --full; boxmeta browser console; boxmeta browser errors; " +
            "boxmeta browser performance; boxmeta browser html page.html; boxmeta browser evaluate \'document.title\'; boxmeta browser stop.\n" +
            "Browser profile, cache, screenshots, HTML exports and console logs are stored under .boxmeta/browser/.\n"
        )
      }
      if (!current.contains("boxmeta browser flags list")) {
        append(
          "\nBrowser launch flags: boxmeta browser flags list; " +
            "boxmeta browser flags add --value=--disable-background-timer-throttling; " +
            "boxmeta browser flags remove --value=--disable-background-timer-throttling; " +
            "boxmeta browser flags reset. Default renderer is SwiftShader software WebGL. " +
            "The browser inherits the Linux sandbox's selected single CPU core. Custom flags persist in " +
            ".boxmeta/browser/flags.txt and take effect after restarting Chromium.\n"
        )
      }
      if (!current.contains("boxmeta browser gpu")) {
        append(
          "\nVerify the active software WebGL renderer and CPU affinity with " +
            "boxmeta browser gpu and boxmeta browser status. SwiftShader is CPU-only; " +
            "it runs on the selected Linux core and is not GPU acceleration. It lowers " +
            "Chromium's security guarantees, so use this development browser only with trusted pages.\n"
        )
      }
    }
    if (additions.isNotEmpty()) {
      tools.appendText(additions)
      syncWorkspaceToTree(context)
    }
  }

  private fun applySessionLimits(context: Context, session: ShellSession, browserActive: Boolean) {
    session.browserBudgetActive.set(browserActive)
    val memoryMiB = memoryLimitMiB(context) + if (browserActive) browserRamExtraMiB(context) else 0
    val swapMiB = swapLimitMiB(context) + if (browserActive) browserSwapExtraMiB(context) else 0
    session.cgroupDirectory?.let { directory ->
      writeControl(File(directory, "memory.max"), (memoryMiB.toLong() * 1024L * 1024L).toString())
      writeControl(File(directory, "memory.swap.max"), (swapMiB.toLong() * 1024L * 1024L).toString())
    }
    val info = File(workspace(context), ".boxmeta/resource-limits")
    info.parentFile?.mkdirs()
    info.appendText("active_ram_limit_mib=$memoryMiB\nactive_swap_limit_mib=$swapMiB\nbrowser_budget_active=$browserActive\n")
  }
  private data class CgroupLocation(val current: File)

  private fun cgroupV2Location(): CgroupLocation? = runCatching {
    val processPath = File("/proc/self/cgroup").readLines()
      .firstOrNull { it.startsWith("0::") }?.substringAfter("0::")?.trim()
      ?: return null
    val mountLine = File("/proc/self/mountinfo").readLines().firstOrNull { line ->
      val separator = line.indexOf(" - ")
      separator > 0 && line.substring(separator + 3).startsWith("cgroup2 ")
    } ?: return null
    val left = mountLine.substringBefore(" - ").split(' ')
    fun decode(value: String) = value.replace("\\040", " ").replace("\\011", "\t")
      .replace("\\134", "\\")
    val mountRoot = decode(left.getOrNull(3) ?: return null).trimEnd('/').ifEmpty { "/" }
    val mountPoint = File(decode(left.getOrNull(4) ?: return null))
    val relative = when {
      mountRoot == "/" -> processPath.trimStart('/')
      processPath == mountRoot -> ""
      processPath.startsWith(mountRoot.trimEnd('/') + "/") ->
        processPath.removePrefix(mountRoot).trimStart('/')
      else -> return null
    }
    CgroupLocation(File(mountPoint, relative))
  }.getOrNull()

  private fun readControl(file: File): String? =
    runCatching { if (file.canRead()) file.readText().trim() else null }.getOrNull()

  private fun writeControl(file: File, value: String): Boolean =
    runCatching { file.writeText(value); true }.getOrDefault(false)

  private fun cgroupDiagnostics(): String {
    val location = cgroupV2Location()
      ?: return "cgroup_v2=unavailable\n"
    val current = location.current
    val controllers = readControl(File(current, "cgroup.controllers")).orEmpty()
    val enabled = readControl(File(current, "cgroup.subtree_control")).orEmpty()
    val available = "memory" in controllers.split(Regex("\\s+"))
    val delegated = "memory" in enabled.split(Regex("\\s+"))
    return buildString {
      append("cgroup_v2=mounted\n")
      append("cgroup_memory_controller_available=").append(available).append('\n')
      append("cgroup_memory_controller_delegated=").append(delegated).append('\n')
      append("cgroup_memory_current_bytes=").append(readControl(File(current, "memory.current")) ?: "unreadable").append('\n')
      append("cgroup_memory_max_bytes=").append(readControl(File(current, "memory.max")) ?: "unreadable").append('\n')
      append("cgroup_swap_current_bytes=").append(readControl(File(current, "memory.swap.current")) ?: "unavailable").append('\n')
      append("cgroup_swap_max_bytes=").append(readControl(File(current, "memory.swap.max")) ?: "unavailable").append('\n')
      append("sandbox_cgroup_available=").append(available && delegated && File(current, "memory.swap.max").exists()).append('\n')
    }
  }

  private fun createSandboxCgroup(context: Context, browserActive: Boolean): File? {
    val parent = cgroupV2Location()?.current ?: return null
    val controllers = readControl(File(parent, "cgroup.controllers")).orEmpty()
    if ("memory" !in controllers.split(Regex("\\s+"))) return null
    val subtreeControl = File(parent, "cgroup.subtree_control")
    var enabled = readControl(subtreeControl).orEmpty()
    if ("memory" !in enabled.split(Regex("\\s+"))) {
      // Only enable the controller when the parent is empty. cgroup v2's
      // no-internal-process rule forbids enabling domain controllers in a
      // populated non-root cgroup; never move or modify the Android app process.
      val parentProcesses = readControl(File(parent, "cgroup.procs"))
      if (parentProcesses.isNullOrBlank() && writeControl(subtreeControl, "+memory")) {
        enabled = readControl(subtreeControl).orEmpty()
      }
    }
    if ("memory" !in enabled.split(Regex("\\s+"))) return null
    val child = File(parent, "boxmeta-sandbox-" + android.os.Process.myPid() + "-" + UUID.randomUUID().toString().take(8))
    if (!child.mkdir()) return null
    val memoryMiB = memoryLimitMiB(context) + if (browserActive) browserRamExtraMiB(context) else 0
    val swapMiB = swapLimitMiB(context) + if (browserActive) browserSwapExtraMiB(context) else 0
    val memoryBytes = memoryMiB.toLong() * 1024L * 1024L
    val swapBytes = swapMiB.toLong() * 1024L * 1024L
    val configured = writeControl(File(child, "memory.max"), memoryBytes.toString()) &&
      File(child, "memory.swap.max").exists() &&
      writeControl(File(child, "memory.swap.max"), swapBytes.toString())
    if (!configured) {
      child.delete()
      return null
    }
    return child
  }

  private fun destroySandboxCgroup(directory: File?) {
    if (directory == null) return
    writeControl(File(directory, "cgroup.kill"), "1")
    runCatching { directory.delete() }
  }

  fun resourceDiagnostics(context: Context): String = buildString {
    append("cpu_core=").append(selectedCpuCore(context)).append('\n')
    append("memory_limit_mib=").append(memoryLimitMiB(context)).append('\n')
    append("swap_limit_mib=").append(swapLimitMiB(context)).append('\n')
    append("browser_ram_extra_mib=").append(browserRamExtraMiB(context)).append('\n')
    append("browser_swap_extra_mib=").append(browserSwapExtraMiB(context)).append('\n')
    append("browser_storage_limit_mib=").append(browserStorageLimitMiB(context)).append('\n')
    append("browser_install_bytes=").append(browserInstallBytes(context)).append('\n')
    append("browser_profile_bytes=").append(browserProfileBytes(context)).append('\n')
    append(cgroupDiagnostics())
  }

  fun stopSession() {
    synchronized(commandLock) { closeShellLocked() }
  }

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
      ensureWorkspaceScaffold(context)
      "Workspace folder: ${tree.name ?: "Selected folder"}. Persistent read/write permission saved; workspace guide and Agent memory are ready."
    }

  private fun syncWorkspaceFromTree(context: Context) {
    val tree = workspaceTreeUri(context)?.let { DocumentFile.fromTreeUri(context, it) } ?: return
    check(tree.canRead()) { "Workspace folder permission was revoked. Choose the folder again." }
    val local = workspace(context)
    check(local.exists() || local.mkdirs()) { "Cannot create the Linux workspace mirror." }

    // Preflight the selected tree before changing the local mirror.
    var estimatedEntries = 0
    var estimatedBytes = 0L
    fun inspectDirectory(source: DocumentFile) {
      for (child in source.listFiles()) {
        estimatedEntries++
        check(estimatedEntries <= 5000) { "Workspace folder contains more than 5,000 entries." }
        if (child.isDirectory) inspectDirectory(child)
        else if (child.isFile) {
          estimatedBytes += child.length().coerceAtLeast(0L)
          check(estimatedBytes <= MAX_WORKSPACE_BYTES) {
            "The selected workspace exceeds Boxmeta's 5 GiB budget. Choose a smaller folder."
          }
        }
      }
    }
    inspectDirectory(tree)

    var entries = 0
    var copiedBytes = 0L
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
            check(deleteTreeWithoutFollowingLinks(target)) { "Cannot replace workspace file $name with a folder." }
          }
          check(target.exists() || target.mkdirs()) { "Cannot create workspace directory $name." }
          copyDirectory(child, target)
        } else if (child.isFile) {
          val temporary = File(target.parentFile, target.name + ".boxmeta-import-" + UUID.randomUUID())
          try {
            context.contentResolver.openInputStream(child.uri)?.use { input ->
              FileOutputStream(temporary).use { output ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                  val count = input.read(buffer)
                  if (count < 0) break
                  copiedBytes += count.toLong()
                  check(copiedBytes <= MAX_WORKSPACE_BYTES) {
                    "The selected workspace exceeded the 5 GiB budget while importing."
                  }
                  output.write(buffer, 0, count)
                }
              }
            } ?: error("Cannot read workspace file $name.")
            if (target.exists()) {
              check(deleteTreeWithoutFollowingLinks(target)) { "Cannot replace workspace item $name." }
            }
            check(temporary.renameTo(target)) { "Cannot activate imported workspace file $name." }
          } finally {
            temporary.delete()
          }
        }
      }
    }
    copyDirectory(tree, local)
  }

  private fun syncWorkspaceToTree(context: Context) {
    val tree = workspaceTreeUri(context)?.let { DocumentFile.fromTreeUri(context, it) } ?: return
    check(tree.canWrite()) { "Workspace folder permission was revoked. Choose the folder again." }
    val local = workspace(context)
    check(directoryBytesWithoutFollowingLinks(local) <= MAX_WORKSPACE_BYTES) {
      "Workspace exceeds the 5 GiB sync budget. Remove files before syncing the selected folder."
    }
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
      ensureWorkspaceScaffold(context)
      return@withContext installBuiltinTools(context)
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

      listOf("workspace", "root", "tmp", "dev", "usr/local/bin").forEach { File(staging, it).mkdirs() }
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
      File(staging, "usr/local/bin/boxmeta").writeText(BOXMETA_COMMANDS)
      File(staging, "usr/local/bin/boxmeta").setExecutable(true, false)
      context.assets.open("boxmeta-browser.py").use { input ->
        FileOutputStream(File(staging, "usr/local/bin/boxmeta-browser.py")).use { output -> input.copyTo(output) }
      }
      File(staging, "usr/local/bin/boxmeta-browser.py").setExecutable(true, false)

      check(directoryBytesWithoutFollowingLinks(staging) <= MAX_ROOTFS_BYTES) {
        "The extracted Alpine root filesystem exceeds the 96 MiB bootstrap limit."
      }
      if (destination.exists()) {
        check(deleteTreeWithoutFollowingLinks(destination)) {
          "Cannot replace the previous incomplete Linux workspace."
        }
      }
      check(staging.renameTo(destination)) { "Cannot activate the installed Linux workspace." }
      ensureWorkspaceScaffold(context)
      installBuiltinTools(context)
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
      refreshBoxmetaCommand(context)
      val cleanupOnly = directoryBytesWithoutFollowingLinks(localWorkspace) > MAX_WORKSPACE_BYTES
      if (cleanupOnly) {
        check(isAllowedWorkspaceCleanupCommand(trimmed)) {
          "Workspace is over the 5 GiB limit. Only a simple rm cleanup command is allowed until files are removed."
        }
        validateWorkspaceCleanupTargets(context, trimmed)
      } else {
        syncWorkspaceFromTree(context)
        ensureWorkspaceScaffold(context)
        check(directoryBytesWithoutFollowingLinks(localWorkspace) <= MAX_WORKSPACE_BYTES) {
          "Workspace exceeds the 5 GiB storage budget after syncing. Remove files before running another command."
        }
      }
      var session = shellSession
      if (session?.memoryExceeded?.get() == true) {
        closeShellLocked()
        return "The previous Linux session was stopped because its process tree exceeded the configured " +
          memoryLimitMiB(context) + " MiB RAM limit. The next command will start a fresh shell."
      }
      if (session == null || !session.process.isAlive) {
        closeShellLocked()
        session = startShell(context)
        shellSession = session
      }
      val active = checkNotNull(session)
      val isBrowserCommand = trimmed.startsWith("boxmeta browser ")
      val isBrowserInstall = trimmed.contains("apk add") && trimmed.contains("chromium-headless-shell")
      val browserAlreadyRunning = browserProcessPid(context) != null
      val browserMayStart = isBrowserInstall ||
        Regex("^boxmeta\\s+browser\\s+(start|open|goto|screenshot|performance|console|errors|html|evaluate)\\b")
          .containsMatchIn(trimmed)
      applySessionLimits(context, active, browserAlreadyRunning || browserMayStart)
      val marker = "__BOXMETA_DONE_" + UUID.randomUUID().toString().replace("-", "") + ":"
      val markerPrefix = "\n" + marker
      try {
        // A single persistent /bin/sh keeps cwd, exports, shell variables and functions
        // across approved commands, like a small command-line session.
        active.writer.write(if (cleanupOnly) "cd /workspace && " + trimmed else trimmed)
        active.writer.newLine()
        active.writer.write("status=\u0024?")
        active.writer.newLine()
        active.writer.write("pwd > /workspace/.boxmeta-cwd")
        active.writer.newLine()
        active.writer.write("printf '\\n" + marker + "%s\\n' \"\\u0024status\"")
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
            append("Stopped: command exceeded 300 seconds. The shell session was restarted.\n")
            append(output)
            if (outputWasTruncated) append("\n[Output truncated at 32 KiB.]")
          }
        }

        val pollFor = minOf(remaining, TimeUnit.MILLISECONDS.toNanos(250))
        val chunk = active.output.poll(pollFor, TimeUnit.NANOSECONDS)
        if (chunk == null) {
          if (active.memoryExceeded.get()) {
            closeShellLocked()
            runCatching { syncWorkspaceToTree(context) }
            return "Stopped: Linux process tree exceeded the configured " +
              memoryLimitMiB(context) + " MiB RAM limit. The complete shell process tree was stopped."
          }
          if (System.nanoTime() >= deadline) {
            closeShellLocked()
            return "Stopped: command exceeded 300 seconds. The shell session was restarted.\n" + output
          }
          continue
        }
        if (chunk == SHELL_EOF) {
          appendBounded(output, pending.toString()).also { outputWasTruncated = outputWasTruncated || it }
          val exceededMemory = active.memoryExceeded.get()
          closeShellLocked()
          runCatching { syncWorkspaceToTree(context) }
          if (exceededMemory) {
            return "Stopped: Linux process tree exceeded the configured " +
              memoryLimitMiB(context) + " MiB RAM limit. The complete shell process tree was stopped."
          }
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
            applySessionLimits(context, active, browserProcessPid(context) != null)
            val afterBytes = directoryBytesWithoutFollowingLinks(localWorkspace)
            val workspaceOverBudget = afterBytes > MAX_WORKSPACE_BYTES
            if (!workspaceOverBudget) syncWorkspaceToTree(context)
            return buildString {
              append("Exit code: ").append(exitCode ?: -1).append('\n')
              if (workspaceOverBudget) {
                append("WORKSPACE LIMIT: output remains in Boxmeta's private mirror and was not synced to the selected folder. Use rm cleanup commands before running other work.\n")
              }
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


  private fun refreshBoxmetaCommand(context: Context) {
    val helper = File(rootFs(context), "usr/local/bin/boxmeta")
    check(helper.parentFile?.exists() == true || helper.parentFile?.mkdirs() == true) {
      "Cannot prepare the Boxmeta Linux helper."
    }
    helper.writeText(BOXMETA_COMMANDS)
    helper.setExecutable(true, false)
    copyBrowserController(context)
    browserDataDirectory(context).mkdirs()
  }

  private fun installBuiltinTools(context: Context): String {
    ensureWorkspaceScaffold(context)
    val marker = File(base(context), ".tools-installed")
    if (marker.isFile && marker.readText().trim() == TOOLS_VERSION) {
      return "Alpine Linux $ALPINE_VERSION and the built-in toolset are already installed."
    }
    val command = "apk add --no-cache python3 py3-pip py3-beautifulsoup4 py3-lxml py3-requests py3-aiohttp py3-pytest ffmpeg git curl wget jq bash coreutils findutils grep sed gawk tar gzip xz zip unzip nano less file tree procps htop openssl ca-certificates w3m util-linux-misc"
    val result = runCommand(context, command)
    if (result.startsWith("Exit code: 0")) {
      marker.writeText(TOOLS_VERSION)
      synchronized(commandLock) { closeShellLocked() }
      return "Alpine Linux $ALPINE_VERSION ready. Installed Python 3, pip, BeautifulSoup, lxml, requests, aiohttp, pytest, FFmpeg, Git, taskset and utilities."
    }
    return "Alpine is installed, but built-in tools could not be installed. Connect to the internet and run: $command\n$result"
  }

  private fun ensureWorkspaceScaffold(context: Context) {
    val root = workspace(context)
    check(root.exists() || root.mkdirs()) { "Cannot create /workspace." }
    val files = mapOf(
      "README.md" to WORKSPACE_README,
      "MEMORY.txt" to USER_MEMORY_TEMPLATE,
      "AGENT_MEMORY.md" to AGENT_MEMORY_TEMPLATE,
      "TOOLS.md" to WORKSPACE_TOOLS,
      ".boxmeta/README.md" to WORKSPACE_META_README,
    )
    var created = false
    for ((relative, content) in files) {
      val target = File(root, relative)
      if (!target.exists()) {
        check(target.parentFile?.exists() == true || target.parentFile?.mkdirs() == true) {
          "Cannot create workspace folder for $relative."
        }
        target.writeText(content.trimIndent() + "\n")
        created = true
      }
    }
    File(root, "projects").mkdirs()
    File(root, "notes").mkdirs()
    if (created) syncWorkspaceToTree(context)
    ensureBrowserInstructions(context)
  }

  private val BOXMETA_COMMANDS = """
    #!/bin/sh
    set -eu
    ROOT=/workspace
    SNAPSHOTS="${'$'}ROOT/.boxmeta/snapshots"
    case "${'$'}{1:-help}" in
      browser
        shift
        exec python3 /usr/local/bin/boxmeta-browser.py "$@"
        ;;
      snapshot
        case "${'$'}{2:-list}" in
          create
            mkdir -p "${'$'}SNAPSHOTS"
            name="${'$'}{3:-${'$'}(date -u +%Y%m%dT%H%M%SZ)}"
            case "${'$'}name" in *[!A-Za-z0-9_.-]*|'') echo "Invalid snapshot name" >&2; exit 2;; esac
            tar -czf "${'$'}SNAPSHOTS/${'$'}name.tar.gz" --exclude='./.boxmeta/snapshots' -C "${'$'}ROOT" .
            echo "Snapshot created: ${'$'}name"
            ;;
          list
            mkdir -p "${'$'}SNAPSHOTS"
            ls -1 "${'$'}SNAPSHOTS"/*.tar.gz 2>/dev/null || echo "No snapshots yet."
            ;;
          restore
            name="${'$'}{3:-}"
            case "${'$'}name" in *[!A-Za-z0-9_.-]*|'') echo "Usage: boxmeta snapshot restore NAME" >&2; exit 2;; esac
            archive="${'$'}SNAPSHOTS/${'$'}name.tar.gz"
            test -f "${'$'}archive" || { echo "Snapshot not found: ${'$'}name" >&2; exit 1; }
            tar -tzf "${'$'}archive" | awk 'BEGIN{bad=0} /^\//{bad=1} {n=split(${'$'}0,a,"/"); for(i=1;i<=n;i++) if(a[i]=="..") bad=1} END{exit bad}'
            tar -xzf "${'$'}archive" -C "${'$'}ROOT"
            echo "Snapshot restored over the current workspace: ${'$'}name"
            ;;
          *) echo "Usage: boxmeta snapshot create [NAME] | list | restore NAME"; exit 2;;
        esac
        ;;
      status
        echo "Workspace: ${'$'}ROOT"
        du -sh "${'$'}ROOT" 2>/dev/null || true
        echo "Configured Linux resource limits:"
        cat "\${'$'}ROOT/.boxmeta/resource-limits" 2>/dev/null || echo "Resource settings are applied when the shell starts."
        echo "Resource diagnostics:"
        cat "\${'$'}ROOT/.boxmeta/resource-limits" 2>/dev/null || true
        echo "CPU: a single selected logical CPU where Android taskset is available."
        echo "Browser: ARM64 Chromium Headless Shell with localhost-only DevTools Protocol; install from the Linux panel."
        ;;
      *)
        echo "Boxmeta Agent Linux helper"
        echo "  boxmeta status"
        echo "  boxmeta snapshot create [NAME]"
        echo "  boxmeta snapshot list"
        echo "  boxmeta snapshot restore NAME"
        echo "  boxmeta browser status|start|open URL|goto URL"
        echo "  boxmeta browser screenshot [FILE] [--full]"
        echo "  boxmeta browser console|errors|performance|html [FILE]|evaluate JS|stop"
        ;;
    esac
  """.trimIndent()
  private val WORKSPACE_README = """
    # Boxmeta Agent Linux workspace

    Persistent working directory for Agent Linux. Keep projects, source files,
    downloads, scripts, notes and exports here. The Agent reads AGENT_MEMORY.md
    and TOOLS.md before Linux tasks.

    Layout: projects/ for project files, notes/ for notes, AGENT_MEMORY.md for
    durable project state, TOOLS.md for tool references, and .boxmeta/snapshots/
    for recovery archives.

    Quick start: python3 --version; ffmpeg -version; git --version; boxmeta status;
    boxmeta snapshot create before-change.

    Workspace admission budget: 5 GiB. RAM and swap use cgroup v2 hard limits
    when Android delegates the memory controller; otherwise RAM uses sampled
    process-tree PSS/RSS plus RLIMIT_AS and isolated swap is unavailable.
    CPU affinity is pinned to the selected logical CPU where supported. Guest
    processes also receive 300 CPU-second and 512 MiB max-file-size limits.
  """

  private val USER_MEMORY_TEMPLATE = """
    User memory (durable, non-secret context)

    - Main device: Redmi 13C, Android 15, 6 GB RAM, Helio G85 / Mali-G52.
    - Development is mobile-first; assume no desktop build or device is available unless the user says otherwise.
    - Prefers Android-compatible, offline-capable, ARM64-first solutions with sensible low-end performance options.
    - User is an indie game developer and values performance, complete implementations and practical results.
    - Communication/work style: direct and detailed; avoid scope creep and unnecessary questions.
    - For coding tasks, prefer full implementations over demos or prototype-only patches.
    - Clearly distinguish changed, built, tested and runtime-verified work. Never claim checks passed without evidence.

    Only retain stable facts the user explicitly shared or asked to remember.
    Keep this file concise. Do not add sensitive traits, secrets, credentials or
    temporary details. Correct or remove outdated entries when asked.
  """

  private val AGENT_MEMORY_TEMPLATE = """
    # Agent memory

    Read before Linux work. Update with concise durable project decisions,
    completed milestones and next steps when useful.

    ## Active projects
    - Project, path/repository, current state and next concrete task.

    ## Decisions and constraints
    - Durable technical decisions and compatibility requirements.

    ## Environment notes
    - Installed-tool details and reproducible commands.

    ## Recovery notes
    - Snapshot names and what they contain.

    Never store passwords, API keys, authentication tokens or other secrets.
    Prefer dated entries and record changes instead of silently erasing history.
  """

  private val WORKSPACE_TOOLS = """
    # Installed tools

    First-time setup installs Python 3, pip, BeautifulSoup, lxml, FFmpeg, Git, curl, wget, jq, Bash,
    coreutils, findutils, grep, sed, gawk, tar, gzip, xz, zip, unzip, nano, less,
    file, tree, procps, htop, OpenSSL, CA certificates, w3m and util-linux-misc
    (taskset for CPU affinity fallback).

    Examples: python3 script.py; python3 -m pip; parse HTML with bs4/lxml;
    render pages as text with w3m -dump URL; ffmpeg -i input.mp4 output.mp3;
    git status; curl -L URL -o file; wget URL; jq . data.json; tar/gzip/xz/zip;
    nano/less/tree/ps/top/htop; w3m https://example.com; boxmeta snapshot create NAME.

    CPU, RAM and swap settings plus cgroup diagnostics are visible in
    /workspace/.boxmeta/resource-limits. The Agent can use linuxShell for
    approved commands, Python, BeautifulSoup/lxml HTML inspection, w3m text
    browsing, FFmpeg, Git, downloads and project files. Once installed, use
    boxmeta browser open URL, goto URL --wait 3, screenshot [FILE] [--full],
    console, errors, performance, html [FILE], evaluate JAVASCRIPT and stop.
    Chromium uses CDP over localhost only and its own configurable RAM, swap
    and storage budget. Browser screenshots, HTML and console exports live
    under /workspace/.boxmeta/browser/.
    Downloads require network access and user command approval. Android SDK/NDK
    and APK build toolchains are intentionally excluded.
  """

  private val WORKSPACE_META_README = """
    # Boxmeta metadata

    Workspace recovery archives live in .boxmeta/snapshots/. They are included
    in the selected workspace folder and count toward its storage budget.
  """


  private fun processTreeUsage(rootPid: Int): ProcessTreeUsage? =
    processTreeUsage(listOf(rootPid))

  /** Union roots so a separately tracked browser child is never counted twice. */
  private fun processTreeUsage(rootPids: List<Int>): ProcessTreeUsage? {
    val roots = rootPids.distinct().filter { it > 1 }
    if (roots.isEmpty()) return null
    val parents = mutableMapOf<Int, ProcessInfo>()
    File("/proc").listFiles()?.forEach { entry ->
      val pid = entry.name.toIntOrNull() ?: return@forEach
      val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: return@forEach
      val parentPid = stat.substringAfterLast(')', "")
        .trim().split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: return@forEach
      parents[pid] = ProcessInfo(parentPid)
    }
    val liveRoots = roots.filter { parents.containsKey(it) }
    if (liveRoots.isEmpty()) return null

    val children = parents.entries.groupBy({ it.value.parentPid }, { it.key })
    val queue = ArrayDeque<Int>()
    val visited = HashSet<Int>()
    val pids = ArrayList<Int>()
    liveRoots.forEach(queue::addLast)
    while (queue.isNotEmpty()) {
      val pid = queue.removeFirst()
      if (!visited.add(pid)) continue
      pids.add(pid)
      children[pid]?.forEach(queue::addLast)
    }

    var memoryBytes = 0L
    for (pid in pids) {
      val processDir = File("/proc/$pid")
      val pssKb = runCatching {
        processDir.resolve("smaps_rollup").useLines { lines ->
          lines.firstOrNull { it.startsWith("Pss:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
        }
      }.getOrNull()
      val memoryKb = pssKb ?: runCatching {
        processDir.resolve("status").useLines { lines ->
          lines.firstOrNull { it.startsWith("VmRSS:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
        }
      }.getOrNull() ?: 0L
      memoryBytes += memoryKb * 1024L
    }
    return ProcessTreeUsage(pids, memoryBytes)
  }

  private fun killProcessTree(process: Process, pids: List<Int>) {
    for (pid in pids.asReversed()) {
      if (pid != android.os.Process.myPid()) {
        runCatching { android.os.Process.killProcess(pid) }
      }
    }
    runCatching { process.destroyForcibly() }
  }

  private fun startShell(context: Context): ShellSession {
    val guest = rootFs(context)
    check(File(guest, "var/lib/boxmeta-browser").exists() ||
      File(guest, "var/lib/boxmeta-browser").mkdirs()) {
      "Cannot prepare the private Chromium profile mount point."
    }
    val dollar = '$'
    // Reserve the optional browser headroom in RLIMIT_AS up front. The kernel
    // cgroup (or process-tree monitor fallback) applies the smaller active cap.
    val memoryLimitKb = (memoryLimitMiB(context) + browserRamExtraMiB(context)) * 1024
    val selectedCore = selectedCpuCore(context)
    val resourceInfo = File(workspace(context), ".boxmeta/resource-limits")
    resourceInfo.parentFile?.mkdirs()
    resourceInfo.writeText(resourceDiagnostics(context) +
      "ram_enforcement=cgroup-v2-memory.max-when-delegated;otherwise-process-tree-pss+RLIMIT_AS\n" +
      "swap_enforcement=cgroup-v2-memory.swap.max-when-delegated;otherwise-unavailable\n"
    )
    val initCommands = mutableListOf(
      "saved_dir=" + dollar + "(cat /workspace/.boxmeta-cwd 2>/dev/null || printf /workspace)",
      "case \"" + dollar + "saved_dir\" in /*) ;; *) saved_dir=/workspace ;; esac",
      "cd \"" + dollar + "saved_dir\" 2>/dev/null || cd /workspace",
      "ulimit -c 0 2>/dev/null || true",
      "ulimit -n 256 2>/dev/null || true",
    )
    // Chromium reserves large virtual address ranges; RLIMIT_AS is unsuitable
    // for a browser process. Once installed, use cgroup memory.max or the
    // process-tree PSS/RSS watchdog for the whole shell/browser process tree.
    if (!browserInstalled(context)) {
      initCommands.add("ulimit -v " + memoryLimitKb + " 2>/dev/null || true")
    }
    initCommands.addAll(listOf(
      "ulimit -t 300 2>/dev/null || true",
      "ulimit -f 1048576 2>/dev/null || true",
      "exec /bin/sh",
    ))
    val initScript = initCommands.joinToString("\n")
    val command = mutableListOf<String>()
    val hostTaskset = File("/system/bin/taskset")
    val hostAffinityApplied = hostTaskset.canExecute() && selectedCore < 64
    if (hostAffinityApplied) {
      command.add(hostTaskset.absolutePath)
      command.add(java.lang.Long.toHexString(1L shl selectedCore))
    }
    command.addAll(listOf(
      proot(context).absolutePath,
      "-0",
      "-r", guest.absolutePath,
      "-b", "/dev/null:/dev/null",
      "-b", "/dev/zero:/dev/zero",
      "-b", "/dev/random:/dev/random",
      "-b", "/dev/urandom:/dev/urandom",
      "-b", workspace(context).absolutePath + ":/workspace",
      "-b", browserDataDirectory(context).absolutePath + ":/var/lib/boxmeta-browser",
      "-w", "/workspace",
    ))
    val guestTaskset = File(guest, "usr/bin/taskset")
    if (!hostAffinityApplied) {
      check(guestTaskset.canExecute()) {
        "Cannot enforce CPU affinity on this Android build. Run Update / repair Linux tools and reopen the workspace."
      }
      command.addAll(listOf("/usr/bin/taskset", "-c", selectedCore.toString(), "--", "/bin/sh", "-c", initScript))
    } else {
      command.addAll(listOf("/bin/sh", "-c", initScript))
    }
    serviceContext = context.applicationContext
    browserDataDirectory(context).mkdirs()
    try {
      LinuxSandboxForegroundService.start(context)
    } catch (error: Exception) {
      serviceContext = null
      throw IllegalStateException("Could not start the persistent Linux foreground service.", error)
    }
    val browserAlreadyActive = browserProcessPid(context) != null
    val cgroupDirectory = createSandboxCgroup(context, browserAlreadyActive)
    val launchGate = File(base(context), "linux-launch-" + UUID.randomUUID().toString() + ".ready")
    launchGate.parentFile?.mkdirs()
    launchGate.delete()
    val launchCommand = if (cgroupDirectory != null) {
      mutableListOf(
        "/system/bin/sh", "-c",
        "gate=\$1; shift; while [ ! -e \"\$gate\" ]; do /system/bin/sleep 0.05; done; exec \"\$@\"",
        "boxmeta-cgroup-launcher", launchGate.absolutePath,
      ).apply { addAll(command) }
    } else command
    val builder = ProcessBuilder(launchCommand)
    builder.directory(guest)
    builder.redirectErrorStream(true)
    builder.environment().apply {
      put("HOME", "/root")
      put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
      put("TERM", "xterm-256color")
      put("LANG", "C.UTF-8")
      put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir)
    }
    val process = try {
      builder.start()
    } catch (error: Exception) {
      destroySandboxCgroup(cgroupDirectory)
      serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
      serviceContext = null
      throw error
    }
    var cgroupActive = false
    if (cgroupDirectory != null) {
      cgroupActive = writeControl(File(cgroupDirectory, "cgroup.procs"), process.pid().toString())
      if (!cgroupActive) destroySandboxCgroup(cgroupDirectory)
      val gateReleased = runCatching { launchGate.createNewFile() }.getOrDefault(false)
      if (!gateReleased) {
        runCatching { process.destroyForcibly() }
        destroySandboxCgroup(cgroupDirectory)
        serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
        serviceContext = null
        throw IllegalStateException("Could not release the Linux sandbox launcher gate.")
      }
    }
    val activeCgroup = cgroupDirectory.takeIf { cgroupActive }
    if (activeCgroup != null) {
      resourceInfo.appendText(
        "session_cgroup=active\n" +
          "session_memory_max_bytes=" + (readControl(File(activeCgroup, "memory.max")) ?: "unreadable") + "\n" +
          "session_swap_max_bytes=" + (readControl(File(activeCgroup, "memory.swap.max")) ?: "unreadable") + "\n"
      )
    } else {
      resourceInfo.appendText("session_cgroup=unavailable;using-fallback\n")
    }
    launchGate.delete()
    val queue = ArrayBlockingQueue<String>(16)
    val writer = BufferedWriter(java.io.OutputStreamWriter(process.outputStream, Charsets.UTF_8))
    val session = ShellSession(
      process = process, writer = writer, output = queue, cgroupDirectory = activeCgroup,
      browserBudgetActive = AtomicBoolean(browserAlreadyActive),
    )
    val memoryGuard = Thread({
      var lastBrowserStorageCheckNanos = 0L
      var lastPssSampleNanos = 0L
      var lastProcessUsage: ProcessTreeUsage? = null
      while (process.isAlive && !session.memoryExceeded.get()) {
        val browserPid = browserProcessPid(context)
        val nowNanos = System.nanoTime()
        if (activeCgroup == null &&
          nowNanos - lastPssSampleNanos >= TimeUnit.SECONDS.toNanos(1)
        ) {
          lastPssSampleNanos = nowNanos
          lastProcessUsage = runCatching {
            processTreeUsage(listOfNotNull(process.pid().toInt(), browserPid))
          }.getOrNull()
        }
        val measuredBytes = if (activeCgroup != null) {
          readControl(File(activeCgroup, "memory.current"))?.toLongOrNull()
        } else {
          lastProcessUsage?.memoryBytes
        }
        val effectiveMemoryLimit = (memoryLimitMiB(context) +
          if (session.browserBudgetActive.get()) browserRamExtraMiB(context) else 0).toLong() * 1024L * 1024L
        if (measuredBytes != null && measuredBytes > effectiveMemoryLimit &&
          session.memoryExceeded.compareAndSet(false, true)
        ) {
          if (activeCgroup != null) writeControl(File(activeCgroup, "cgroup.kill"), "1")
          else {
            runCatching {
              processTreeUsage(listOfNotNull(process.pid().toInt(), browserPid))
            }.getOrNull()?.pids.orEmpty().asReversed()
              .forEach { pid -> runCatching { android.os.Process.killProcess(pid) } }
            runCatching { process.destroyForcibly() }
          }
          break
        }
        if (browserPid != null &&
          nowNanos - lastBrowserStorageCheckNanos >= TimeUnit.SECONDS.toNanos(5)
        ) {
          lastBrowserStorageCheckNanos = nowNanos
          val used = browserInstallBytes(context) + browserProfileBytes(context)
          val max = browserStorageLimitMiB(context).toLong() * 1024L * 1024L
          if (used > max) {
            lastProcessUsage?.pids.orEmpty().asReversed().forEach { pid ->
              runCatching { android.os.Process.killProcess(pid) }
            }
            runCatching {
              File(browserDirectory(context), "storage-limit.txt")
                .writeText("Browser stopped: storage budget exceeded ($used bytes > $max bytes).\n")
            }
            applySessionLimits(context, session, false)
          }
        }
        try {
          Thread.sleep(250)
        } catch (_: InterruptedException) {
          break
        }
      }
    }, "BoxLinuxMemoryGuard").apply {
      isDaemon = true
      start()
    }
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
    return session
  }

  private fun closeShellLocked() {
    val session = shellSession
    if (session == null) {
      serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
      serviceContext = null
      return
    }
    shellSession = null
    val browserPid = serviceContext?.let(::browserProcessPid)
    val pids = processTreeUsage(listOfNotNull(session.process.pid().toInt(), browserPid))
      ?.pids.orEmpty()
    runCatching { session.writer.close() }
    if (session.cgroupDirectory != null) {
      writeControl(File(session.cgroupDirectory, "cgroup.kill"), "1")
    }
    killProcessTree(session.process, pids)
    destroySandboxCgroup(session.cgroupDirectory)
    serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
    serviceContext = null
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
}ROOT/.boxmeta/resource-limits" 2>/dev/null || echo "Resource settings are applied when the shell starts."
        echo "Resource diagnostics:"
        cat "${' 2>/dev/null || true
        echo "CPU: a single selected logical CPU where Android taskset is available."
        echo "Browser: ARM64 Chromium Headless Shell with localhost-only DevTools Protocol; install from the Linux panel."
        ;;
      *)
        echo "Boxmeta Agent Linux helper"
        echo "  boxmeta status"
        echo "  boxmeta snapshot create [NAME]"
        echo "  boxmeta snapshot list"
        echo "  boxmeta snapshot restore NAME"
        echo "  boxmeta browser status|start|open URL|goto URL"
        echo "  boxmeta browser screenshot [FILE] [--full]"
        echo "  boxmeta browser console|errors|performance|html [FILE]|evaluate JS|stop"
        ;;
    esac
  """.trimIndent()
  private val WORKSPACE_README = """
    # Boxmeta Agent Linux workspace

    Persistent working directory for Agent Linux. Keep projects, source files,
    downloads, scripts, notes and exports here. The Agent reads AGENT_MEMORY.md
    and TOOLS.md before Linux tasks.

    Layout: projects/ for project files, notes/ for notes, AGENT_MEMORY.md for
    durable project state, TOOLS.md for tool references, and .boxmeta/snapshots/
    for recovery archives.

    Quick start: python3 --version; ffmpeg -version; git --version; boxmeta status;
    boxmeta snapshot create before-change.

    Workspace admission budget: 5 GiB. RAM and swap use cgroup v2 hard limits
    when Android delegates the memory controller; otherwise RAM uses sampled
    process-tree PSS/RSS plus RLIMIT_AS and isolated swap is unavailable.
    CPU affinity is pinned to the selected logical CPU where supported. Guest
    processes also receive 300 CPU-second and 512 MiB max-file-size limits.
  """

  private val USER_MEMORY_TEMPLATE = """
    User memory (durable, non-secret context)

    - Main device: Redmi 13C, Android 15, 6 GB RAM, Helio G85 / Mali-G52.
    - Development is mobile-first; assume no desktop build or device is available unless the user says otherwise.
    - Prefers Android-compatible, offline-capable, ARM64-first solutions with sensible low-end performance options.
    - User is an indie game developer and values performance, complete implementations and practical results.
    - Communication/work style: direct and detailed; avoid scope creep and unnecessary questions.
    - For coding tasks, prefer full implementations over demos or prototype-only patches.
    - Clearly distinguish changed, built, tested and runtime-verified work. Never claim checks passed without evidence.

    Only retain stable facts the user explicitly shared or asked to remember.
    Keep this file concise. Do not add sensitive traits, secrets, credentials or
    temporary details. Correct or remove outdated entries when asked.
  """

  private val AGENT_MEMORY_TEMPLATE = """
    # Agent memory

    Read before Linux work. Update with concise durable project decisions,
    completed milestones and next steps when useful.

    ## Active projects
    - Project, path/repository, current state and next concrete task.

    ## Decisions and constraints
    - Durable technical decisions and compatibility requirements.

    ## Environment notes
    - Installed-tool details and reproducible commands.

    ## Recovery notes
    - Snapshot names and what they contain.

    Never store passwords, API keys, authentication tokens or other secrets.
    Prefer dated entries and record changes instead of silently erasing history.
  """

  private val WORKSPACE_TOOLS = """
    # Installed tools

    First-time setup installs Python 3, pip, BeautifulSoup, lxml, FFmpeg, Git, curl, wget, jq, Bash,
    coreutils, findutils, grep, sed, gawk, tar, gzip, xz, zip, unzip, nano, less,
    file, tree, procps, htop, OpenSSL, CA certificates, w3m and util-linux-misc
    (taskset for CPU affinity fallback).

    Examples: python3 script.py; python3 -m pip; parse HTML with bs4/lxml;
    render pages as text with w3m -dump URL; ffmpeg -i input.mp4 output.mp3;
    git status; curl -L URL -o file; wget URL; jq . data.json; tar/gzip/xz/zip;
    nano/less/tree/ps/top/htop; w3m https://example.com; boxmeta snapshot create NAME.

    CPU, RAM and swap settings plus cgroup diagnostics are visible in
    /workspace/.boxmeta/resource-limits. The Agent can use linuxShell for
    approved commands, Python, BeautifulSoup/lxml HTML inspection, w3m text
    browsing, FFmpeg, Git, downloads and project files. Once installed, use
    boxmeta browser open URL, goto URL --wait 3, screenshot [FILE] [--full],
    console, errors, performance, html [FILE], evaluate JAVASCRIPT and stop.
    Chromium uses CDP over localhost only and its own configurable RAM, swap
    and storage budget. Browser screenshots, HTML and console exports live
    under /workspace/.boxmeta/browser/.
    Downloads require network access and user command approval. Android SDK/NDK
    and APK build toolchains are intentionally excluded.
  """

  private val WORKSPACE_META_README = """
    # Boxmeta metadata

    Workspace recovery archives live in .boxmeta/snapshots/. They are included
    in the selected workspace folder and count toward its storage budget.
  """


  private fun processTreeUsage(rootPid: Int): ProcessTreeUsage? =
    processTreeUsage(listOf(rootPid))

  /** Union roots so a separately tracked browser child is never counted twice. */
  private fun processTreeUsage(rootPids: List<Int>): ProcessTreeUsage? {
    val roots = rootPids.distinct().filter { it > 1 }
    if (roots.isEmpty()) return null
    val parents = mutableMapOf<Int, ProcessInfo>()
    File("/proc").listFiles()?.forEach { entry ->
      val pid = entry.name.toIntOrNull() ?: return@forEach
      val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: return@forEach
      val parentPid = stat.substringAfterLast(')', "")
        .trim().split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: return@forEach
      parents[pid] = ProcessInfo(parentPid)
    }
    val liveRoots = roots.filter { parents.containsKey(it) }
    if (liveRoots.isEmpty()) return null

    val children = parents.entries.groupBy({ it.value.parentPid }, { it.key })
    val queue = ArrayDeque<Int>()
    val visited = HashSet<Int>()
    val pids = ArrayList<Int>()
    liveRoots.forEach(queue::addLast)
    while (queue.isNotEmpty()) {
      val pid = queue.removeFirst()
      if (!visited.add(pid)) continue
      pids.add(pid)
      children[pid]?.forEach(queue::addLast)
    }

    var memoryBytes = 0L
    for (pid in pids) {
      val processDir = File("/proc/$pid")
      val pssKb = runCatching {
        processDir.resolve("smaps_rollup").useLines { lines ->
          lines.firstOrNull { it.startsWith("Pss:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
        }
      }.getOrNull()
      val memoryKb = pssKb ?: runCatching {
        processDir.resolve("status").useLines { lines ->
          lines.firstOrNull { it.startsWith("VmRSS:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
        }
      }.getOrNull() ?: 0L
      memoryBytes += memoryKb * 1024L
    }
    return ProcessTreeUsage(pids, memoryBytes)
  }

  private fun killProcessTree(process: Process, pids: List<Int>) {
    for (pid in pids.asReversed()) {
      if (pid != android.os.Process.myPid()) {
        runCatching { android.os.Process.killProcess(pid) }
      }
    }
    runCatching { process.destroyForcibly() }
  }

  private fun startShell(context: Context): ShellSession {
    val guest = rootFs(context)
    check(File(guest, "var/lib/boxmeta-browser").exists() ||
      File(guest, "var/lib/boxmeta-browser").mkdirs()) {
      "Cannot prepare the private Chromium profile mount point."
    }
    val dollar = '$'
    // Reserve the optional browser headroom in RLIMIT_AS up front. The kernel
    // cgroup (or process-tree monitor fallback) applies the smaller active cap.
    val memoryLimitKb = (memoryLimitMiB(context) + browserRamExtraMiB(context)) * 1024
    val selectedCore = selectedCpuCore(context)
    val resourceInfo = File(workspace(context), ".boxmeta/resource-limits")
    resourceInfo.parentFile?.mkdirs()
    resourceInfo.writeText(resourceDiagnostics(context) +
      "ram_enforcement=cgroup-v2-memory.max-when-delegated;otherwise-process-tree-pss+RLIMIT_AS\n" +
      "swap_enforcement=cgroup-v2-memory.swap.max-when-delegated;otherwise-unavailable\n"
    )
    val initCommands = mutableListOf(
      "saved_dir=" + dollar + "(cat /workspace/.boxmeta-cwd 2>/dev/null || printf /workspace)",
      "case \"" + dollar + "saved_dir\" in /*) ;; *) saved_dir=/workspace ;; esac",
      "cd \"" + dollar + "saved_dir\" 2>/dev/null || cd /workspace",
      "ulimit -c 0 2>/dev/null || true",
      "ulimit -n 256 2>/dev/null || true",
    )
    // Chromium reserves large virtual address ranges; RLIMIT_AS is unsuitable
    // for a browser process. Once installed, use cgroup memory.max or the
    // process-tree PSS/RSS watchdog for the whole shell/browser process tree.
    if (!browserInstalled(context)) {
      initCommands.add("ulimit -v " + memoryLimitKb + " 2>/dev/null || true")
    }
    initCommands.addAll(listOf(
      "ulimit -t 300 2>/dev/null || true",
      "ulimit -f 1048576 2>/dev/null || true",
      "exec /bin/sh",
    ))
    val initScript = initCommands.joinToString("\n")
    val command = mutableListOf<String>()
    val hostTaskset = File("/system/bin/taskset")
    val hostAffinityApplied = hostTaskset.canExecute() && selectedCore < 64
    if (hostAffinityApplied) {
      command.add(hostTaskset.absolutePath)
      command.add(java.lang.Long.toHexString(1L shl selectedCore))
    }
    command.addAll(listOf(
      proot(context).absolutePath,
      "-0",
      "-r", guest.absolutePath,
      "-b", "/dev/null:/dev/null",
      "-b", "/dev/zero:/dev/zero",
      "-b", "/dev/random:/dev/random",
      "-b", "/dev/urandom:/dev/urandom",
      "-b", workspace(context).absolutePath + ":/workspace",
      "-b", browserDataDirectory(context).absolutePath + ":/var/lib/boxmeta-browser",
      "-w", "/workspace",
    ))
    val guestTaskset = File(guest, "usr/bin/taskset")
    if (!hostAffinityApplied) {
      check(guestTaskset.canExecute()) {
        "Cannot enforce CPU affinity on this Android build. Run Update / repair Linux tools and reopen the workspace."
      }
      command.addAll(listOf("/usr/bin/taskset", "-c", selectedCore.toString(), "--", "/bin/sh", "-c", initScript))
    } else {
      command.addAll(listOf("/bin/sh", "-c", initScript))
    }
    serviceContext = context.applicationContext
    browserDataDirectory(context).mkdirs()
    try {
      LinuxSandboxForegroundService.start(context)
    } catch (error: Exception) {
      serviceContext = null
      throw IllegalStateException("Could not start the persistent Linux foreground service.", error)
    }
    val browserAlreadyActive = browserProcessPid(context) != null
    val cgroupDirectory = createSandboxCgroup(context, browserAlreadyActive)
    val launchGate = File(base(context), "linux-launch-" + UUID.randomUUID().toString() + ".ready")
    launchGate.parentFile?.mkdirs()
    launchGate.delete()
    val launchCommand = if (cgroupDirectory != null) {
      mutableListOf(
        "/system/bin/sh", "-c",
        "gate=\$1; shift; while [ ! -e \"\$gate\" ]; do /system/bin/sleep 0.05; done; exec \"\$@\"",
        "boxmeta-cgroup-launcher", launchGate.absolutePath,
      ).apply { addAll(command) }
    } else command
    val builder = ProcessBuilder(launchCommand)
    builder.directory(guest)
    builder.redirectErrorStream(true)
    builder.environment().apply {
      put("HOME", "/root")
      put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
      put("TERM", "xterm-256color")
      put("LANG", "C.UTF-8")
      put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir)
    }
    val process = try {
      builder.start()
    } catch (error: Exception) {
      destroySandboxCgroup(cgroupDirectory)
      serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
      serviceContext = null
      throw error
    }
    var cgroupActive = false
    if (cgroupDirectory != null) {
      cgroupActive = writeControl(File(cgroupDirectory, "cgroup.procs"), process.pid().toString())
      if (!cgroupActive) destroySandboxCgroup(cgroupDirectory)
      val gateReleased = runCatching { launchGate.createNewFile() }.getOrDefault(false)
      if (!gateReleased) {
        runCatching { process.destroyForcibly() }
        destroySandboxCgroup(cgroupDirectory)
        serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
        serviceContext = null
        throw IllegalStateException("Could not release the Linux sandbox launcher gate.")
      }
    }
    val activeCgroup = cgroupDirectory.takeIf { cgroupActive }
    if (activeCgroup != null) {
      resourceInfo.appendText(
        "session_cgroup=active\n" +
          "session_memory_max_bytes=" + (readControl(File(activeCgroup, "memory.max")) ?: "unreadable") + "\n" +
          "session_swap_max_bytes=" + (readControl(File(activeCgroup, "memory.swap.max")) ?: "unreadable") + "\n"
      )
    } else {
      resourceInfo.appendText("session_cgroup=unavailable;using-fallback\n")
    }
    launchGate.delete()
    val queue = ArrayBlockingQueue<String>(16)
    val writer = BufferedWriter(java.io.OutputStreamWriter(process.outputStream, Charsets.UTF_8))
    val session = ShellSession(
      process = process, writer = writer, output = queue, cgroupDirectory = activeCgroup,
      browserBudgetActive = AtomicBoolean(browserAlreadyActive),
    )
    val memoryGuard = Thread({
      var lastBrowserStorageCheckNanos = 0L
      var lastPssSampleNanos = 0L
      var lastProcessUsage: ProcessTreeUsage? = null
      while (process.isAlive && !session.memoryExceeded.get()) {
        val browserPid = browserProcessPid(context)
        val nowNanos = System.nanoTime()
        if (activeCgroup == null &&
          nowNanos - lastPssSampleNanos >= TimeUnit.SECONDS.toNanos(1)
        ) {
          lastPssSampleNanos = nowNanos
          lastProcessUsage = runCatching {
            processTreeUsage(listOfNotNull(process.pid().toInt(), browserPid))
          }.getOrNull()
        }
        val measuredBytes = if (activeCgroup != null) {
          readControl(File(activeCgroup, "memory.current"))?.toLongOrNull()
        } else {
          lastProcessUsage?.memoryBytes
        }
        val effectiveMemoryLimit = (memoryLimitMiB(context) +
          if (session.browserBudgetActive.get()) browserRamExtraMiB(context) else 0).toLong() * 1024L * 1024L
        if (measuredBytes != null && measuredBytes > effectiveMemoryLimit &&
          session.memoryExceeded.compareAndSet(false, true)
        ) {
          if (activeCgroup != null) writeControl(File(activeCgroup, "cgroup.kill"), "1")
          else {
            runCatching {
              processTreeUsage(listOfNotNull(process.pid().toInt(), browserPid))
            }.getOrNull()?.pids.orEmpty().asReversed()
              .forEach { pid -> runCatching { android.os.Process.killProcess(pid) } }
            runCatching { process.destroyForcibly() }
          }
          break
        }
        if (browserPid != null &&
          nowNanos - lastBrowserStorageCheckNanos >= TimeUnit.SECONDS.toNanos(5)
        ) {
          lastBrowserStorageCheckNanos = nowNanos
          val used = browserInstallBytes(context) + browserProfileBytes(context)
          val max = browserStorageLimitMiB(context).toLong() * 1024L * 1024L
          if (used > max) {
            lastProcessUsage?.pids.orEmpty().asReversed().forEach { pid ->
              runCatching { android.os.Process.killProcess(pid) }
            }
            runCatching {
              File(browserDirectory(context), "storage-limit.txt")
                .writeText("Browser stopped: storage budget exceeded ($used bytes > $max bytes).\n")
            }
            applySessionLimits(context, session, false)
          }
        }
        try {
          Thread.sleep(250)
        } catch (_: InterruptedException) {
          break
        }
      }
    }, "BoxLinuxMemoryGuard").apply {
      isDaemon = true
      start()
    }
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
    return session
  }

  private fun closeShellLocked() {
    val session = shellSession
    if (session == null) {
      serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
      serviceContext = null
      return
    }
    shellSession = null
    val browserPid = serviceContext?.let(::browserProcessPid)
    val pids = processTreeUsage(listOfNotNull(session.process.pid().toInt(), browserPid))
      ?.pids.orEmpty()
    runCatching { session.writer.close() }
    if (session.cgroupDirectory != null) {
      writeControl(File(session.cgroupDirectory, "cgroup.kill"), "1")
    }
    killProcessTree(session.process, pids)
    destroySandboxCgroup(session.cgroupDirectory)
    serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
    serviceContext = null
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
}ROOT/.boxmeta/resource-limits" 2>/dev/null || true
        echo "CPU: a single selected logical CPU where Android taskset is available."
        echo "Browser: ARM64 Chromium Headless Shell with localhost-only DevTools Protocol; install from the Linux panel."
        ;;
      *)
        echo "Boxmeta Agent Linux helper"
        echo "  boxmeta status"
        echo "  boxmeta snapshot create [NAME]"
        echo "  boxmeta snapshot list"
        echo "  boxmeta snapshot restore NAME"
        echo "  boxmeta browser status|start|open URL|goto URL"
        echo "  boxmeta browser screenshot [FILE] [--full]"
        echo "  boxmeta browser console|errors|performance|html [FILE]|evaluate JS|stop"
        ;;
    esac
  """.trimIndent()
  private val WORKSPACE_README = """
    # Boxmeta Agent Linux workspace

    Persistent working directory for Agent Linux. Keep projects, source files,
    downloads, scripts, notes and exports here. The Agent reads AGENT_MEMORY.md
    and TOOLS.md before Linux tasks.

    Layout: projects/ for project files, notes/ for notes, AGENT_MEMORY.md for
    durable project state, TOOLS.md for tool references, and .boxmeta/snapshots/
    for recovery archives.

    Quick start: python3 --version; ffmpeg -version; git --version; boxmeta status;
    boxmeta snapshot create before-change.

    Workspace admission budget: 5 GiB. RAM and swap use cgroup v2 hard limits
    when Android delegates the memory controller; otherwise RAM uses sampled
    process-tree PSS/RSS plus RLIMIT_AS and isolated swap is unavailable.
    CPU affinity is pinned to the selected logical CPU where supported. Guest
    processes also receive 300 CPU-second and 512 MiB max-file-size limits.
  """

  private val USER_MEMORY_TEMPLATE = """
    User memory (durable, non-secret context)

    - Main device: Redmi 13C, Android 15, 6 GB RAM, Helio G85 / Mali-G52.
    - Development is mobile-first; assume no desktop build or device is available unless the user says otherwise.
    - Prefers Android-compatible, offline-capable, ARM64-first solutions with sensible low-end performance options.
    - User is an indie game developer and values performance, complete implementations and practical results.
    - Communication/work style: direct and detailed; avoid scope creep and unnecessary questions.
    - For coding tasks, prefer full implementations over demos or prototype-only patches.
    - Clearly distinguish changed, built, tested and runtime-verified work. Never claim checks passed without evidence.

    Only retain stable facts the user explicitly shared or asked to remember.
    Keep this file concise. Do not add sensitive traits, secrets, credentials or
    temporary details. Correct or remove outdated entries when asked.
  """

  private val AGENT_MEMORY_TEMPLATE = """
    # Agent memory

    Read before Linux work. Update with concise durable project decisions,
    completed milestones and next steps when useful.

    ## Active projects
    - Project, path/repository, current state and next concrete task.

    ## Decisions and constraints
    - Durable technical decisions and compatibility requirements.

    ## Environment notes
    - Installed-tool details and reproducible commands.

    ## Recovery notes
    - Snapshot names and what they contain.

    Never store passwords, API keys, authentication tokens or other secrets.
    Prefer dated entries and record changes instead of silently erasing history.
  """

  private val WORKSPACE_TOOLS = """
    # Installed tools

    First-time setup installs Python 3, pip, BeautifulSoup, lxml, FFmpeg, Git, curl, wget, jq, Bash,
    coreutils, findutils, grep, sed, gawk, tar, gzip, xz, zip, unzip, nano, less,
    file, tree, procps, htop, OpenSSL, CA certificates, w3m and util-linux-misc
    (taskset for CPU affinity fallback).

    Examples: python3 script.py; python3 -m pip; parse HTML with bs4/lxml;
    render pages as text with w3m -dump URL; ffmpeg -i input.mp4 output.mp3;
    git status; curl -L URL -o file; wget URL; jq . data.json; tar/gzip/xz/zip;
    nano/less/tree/ps/top/htop; w3m https://example.com; boxmeta snapshot create NAME.

    CPU, RAM and swap settings plus cgroup diagnostics are visible in
    /workspace/.boxmeta/resource-limits. The Agent can use linuxShell for
    approved commands, Python, BeautifulSoup/lxml HTML inspection, w3m text
    browsing, FFmpeg, Git, downloads and project files. Once installed, use
    boxmeta browser open URL, goto URL --wait 3, screenshot [FILE] [--full],
    console, errors, performance, html [FILE], evaluate JAVASCRIPT and stop.
    Chromium uses CDP over localhost only and its own configurable RAM, swap
    and storage budget. Browser screenshots, HTML and console exports live
    under /workspace/.boxmeta/browser/.
    Downloads require network access and user command approval. Android SDK/NDK
    and APK build toolchains are intentionally excluded.
  """

  private val WORKSPACE_META_README = """
    # Boxmeta metadata

    Workspace recovery archives live in .boxmeta/snapshots/. They are included
    in the selected workspace folder and count toward its storage budget.
  """


  private fun processTreeUsage(rootPid: Int): ProcessTreeUsage? =
    processTreeUsage(listOf(rootPid))

  /** Union roots so a separately tracked browser child is never counted twice. */
  private fun processTreeUsage(rootPids: List<Int>): ProcessTreeUsage? {
    val roots = rootPids.distinct().filter { it > 1 }
    if (roots.isEmpty()) return null
    val parents = mutableMapOf<Int, ProcessInfo>()
    File("/proc").listFiles()?.forEach { entry ->
      val pid = entry.name.toIntOrNull() ?: return@forEach
      val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: return@forEach
      val parentPid = stat.substringAfterLast(')', "")
        .trim().split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: return@forEach
      parents[pid] = ProcessInfo(parentPid)
    }
    val liveRoots = roots.filter { parents.containsKey(it) }
    if (liveRoots.isEmpty()) return null

    val children = parents.entries.groupBy({ it.value.parentPid }, { it.key })
    val queue = ArrayDeque<Int>()
    val visited = HashSet<Int>()
    val pids = ArrayList<Int>()
    liveRoots.forEach(queue::addLast)
    while (queue.isNotEmpty()) {
      val pid = queue.removeFirst()
      if (!visited.add(pid)) continue
      pids.add(pid)
      children[pid]?.forEach(queue::addLast)
    }

    var memoryBytes = 0L
    for (pid in pids) {
      val processDir = File("/proc/$pid")
      val pssKb = runCatching {
        processDir.resolve("smaps_rollup").useLines { lines ->
          lines.firstOrNull { it.startsWith("Pss:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
        }
      }.getOrNull()
      val memoryKb = pssKb ?: runCatching {
        processDir.resolve("status").useLines { lines ->
          lines.firstOrNull { it.startsWith("VmRSS:") }
            ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
        }
      }.getOrNull() ?: 0L
      memoryBytes += memoryKb * 1024L
    }
    return ProcessTreeUsage(pids, memoryBytes)
  }

  private fun killProcessTree(process: Process, pids: List<Int>) {
    for (pid in pids.asReversed()) {
      if (pid != android.os.Process.myPid()) {
        runCatching { android.os.Process.killProcess(pid) }
      }
    }
    runCatching { process.destroyForcibly() }
  }

  private fun startShell(context: Context): ShellSession {
    val guest = rootFs(context)
    check(File(guest, "var/lib/boxmeta-browser").exists() ||
      File(guest, "var/lib/boxmeta-browser").mkdirs()) {
      "Cannot prepare the private Chromium profile mount point."
    }
    val dollar = '$'
    // Reserve the optional browser headroom in RLIMIT_AS up front. The kernel
    // cgroup (or process-tree monitor fallback) applies the smaller active cap.
    val memoryLimitKb = (memoryLimitMiB(context) + browserRamExtraMiB(context)) * 1024
    val selectedCore = selectedCpuCore(context)
    val resourceInfo = File(workspace(context), ".boxmeta/resource-limits")
    resourceInfo.parentFile?.mkdirs()
    resourceInfo.writeText(resourceDiagnostics(context) +
      "ram_enforcement=cgroup-v2-memory.max-when-delegated;otherwise-process-tree-pss+RLIMIT_AS\n" +
      "swap_enforcement=cgroup-v2-memory.swap.max-when-delegated;otherwise-unavailable\n"
    )
    val initCommands = mutableListOf(
      "saved_dir=" + dollar + "(cat /workspace/.boxmeta-cwd 2>/dev/null || printf /workspace)",
      "case \"" + dollar + "saved_dir\" in /*) ;; *) saved_dir=/workspace ;; esac",
      "cd \"" + dollar + "saved_dir\" 2>/dev/null || cd /workspace",
      "ulimit -c 0 2>/dev/null || true",
      "ulimit -n 256 2>/dev/null || true",
    )
    // Chromium reserves large virtual address ranges; RLIMIT_AS is unsuitable
    // for a browser process. Once installed, use cgroup memory.max or the
    // process-tree PSS/RSS watchdog for the whole shell/browser process tree.
    if (!browserInstalled(context)) {
      initCommands.add("ulimit -v " + memoryLimitKb + " 2>/dev/null || true")
    }
    initCommands.addAll(listOf(
      "ulimit -t 300 2>/dev/null || true",
      "ulimit -f 1048576 2>/dev/null || true",
      "exec /bin/sh",
    ))
    val initScript = initCommands.joinToString("\n")
    val command = mutableListOf<String>()
    val hostTaskset = File("/system/bin/taskset")
    val hostAffinityApplied = hostTaskset.canExecute() && selectedCore < 64
    if (hostAffinityApplied) {
      command.add(hostTaskset.absolutePath)
      command.add(java.lang.Long.toHexString(1L shl selectedCore))
    }
    command.addAll(listOf(
      proot(context).absolutePath,
      "-0",
      "-r", guest.absolutePath,
      "-b", "/dev/null:/dev/null",
      "-b", "/dev/zero:/dev/zero",
      "-b", "/dev/random:/dev/random",
      "-b", "/dev/urandom:/dev/urandom",
      "-b", workspace(context).absolutePath + ":/workspace",
      "-b", browserDataDirectory(context).absolutePath + ":/var/lib/boxmeta-browser",
      "-w", "/workspace",
    ))
    val guestTaskset = File(guest, "usr/bin/taskset")
    if (!hostAffinityApplied) {
      check(guestTaskset.canExecute()) {
        "Cannot enforce CPU affinity on this Android build. Run Update / repair Linux tools and reopen the workspace."
      }
      command.addAll(listOf("/usr/bin/taskset", "-c", selectedCore.toString(), "--", "/bin/sh", "-c", initScript))
    } else {
      command.addAll(listOf("/bin/sh", "-c", initScript))
    }
    serviceContext = context.applicationContext
    browserDataDirectory(context).mkdirs()
    try {
      LinuxSandboxForegroundService.start(context)
    } catch (error: Exception) {
      serviceContext = null
      throw IllegalStateException("Could not start the persistent Linux foreground service.", error)
    }
    val browserAlreadyActive = browserProcessPid(context) != null
    val cgroupDirectory = createSandboxCgroup(context, browserAlreadyActive)
    val launchGate = File(base(context), "linux-launch-" + UUID.randomUUID().toString() + ".ready")
    launchGate.parentFile?.mkdirs()
    launchGate.delete()
    val launchCommand = if (cgroupDirectory != null) {
      mutableListOf(
        "/system/bin/sh", "-c",
        "gate=\$1; shift; while [ ! -e \"\$gate\" ]; do /system/bin/sleep 0.05; done; exec \"\$@\"",
        "boxmeta-cgroup-launcher", launchGate.absolutePath,
      ).apply { addAll(command) }
    } else command
    val builder = ProcessBuilder(launchCommand)
    builder.directory(guest)
    builder.redirectErrorStream(true)
    builder.environment().apply {
      put("HOME", "/root")
      put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
      put("TERM", "xterm-256color")
      put("LANG", "C.UTF-8")
      put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir)
    }
    val process = try {
      builder.start()
    } catch (error: Exception) {
      destroySandboxCgroup(cgroupDirectory)
      serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
      serviceContext = null
      throw error
    }
    var cgroupActive = false
    if (cgroupDirectory != null) {
      cgroupActive = writeControl(File(cgroupDirectory, "cgroup.procs"), process.pid().toString())
      if (!cgroupActive) destroySandboxCgroup(cgroupDirectory)
      val gateReleased = runCatching { launchGate.createNewFile() }.getOrDefault(false)
      if (!gateReleased) {
        runCatching { process.destroyForcibly() }
        destroySandboxCgroup(cgroupDirectory)
        serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
        serviceContext = null
        throw IllegalStateException("Could not release the Linux sandbox launcher gate.")
      }
    }
    val activeCgroup = cgroupDirectory.takeIf { cgroupActive }
    if (activeCgroup != null) {
      resourceInfo.appendText(
        "session_cgroup=active\n" +
          "session_memory_max_bytes=" + (readControl(File(activeCgroup, "memory.max")) ?: "unreadable") + "\n" +
          "session_swap_max_bytes=" + (readControl(File(activeCgroup, "memory.swap.max")) ?: "unreadable") + "\n"
      )
    } else {
      resourceInfo.appendText("session_cgroup=unavailable;using-fallback\n")
    }
    launchGate.delete()
    val queue = ArrayBlockingQueue<String>(16)
    val writer = BufferedWriter(java.io.OutputStreamWriter(process.outputStream, Charsets.UTF_8))
    val session = ShellSession(
      process = process, writer = writer, output = queue, cgroupDirectory = activeCgroup,
      browserBudgetActive = AtomicBoolean(browserAlreadyActive),
    )
    val memoryGuard = Thread({
      var lastBrowserStorageCheckNanos = 0L
      var lastPssSampleNanos = 0L
      var lastProcessUsage: ProcessTreeUsage? = null
      while (process.isAlive && !session.memoryExceeded.get()) {
        val browserPid = browserProcessPid(context)
        val nowNanos = System.nanoTime()
        if (activeCgroup == null &&
          nowNanos - lastPssSampleNanos >= TimeUnit.SECONDS.toNanos(1)
        ) {
          lastPssSampleNanos = nowNanos
          lastProcessUsage = runCatching {
            processTreeUsage(listOfNotNull(process.pid().toInt(), browserPid))
          }.getOrNull()
        }
        val measuredBytes = if (activeCgroup != null) {
          readControl(File(activeCgroup, "memory.current"))?.toLongOrNull()
        } else {
          lastProcessUsage?.memoryBytes
        }
        val effectiveMemoryLimit = (memoryLimitMiB(context) +
          if (session.browserBudgetActive.get()) browserRamExtraMiB(context) else 0).toLong() * 1024L * 1024L
        if (measuredBytes != null && measuredBytes > effectiveMemoryLimit &&
          session.memoryExceeded.compareAndSet(false, true)
        ) {
          if (activeCgroup != null) writeControl(File(activeCgroup, "cgroup.kill"), "1")
          else {
            runCatching {
              processTreeUsage(listOfNotNull(process.pid().toInt(), browserPid))
            }.getOrNull()?.pids.orEmpty().asReversed()
              .forEach { pid -> runCatching { android.os.Process.killProcess(pid) } }
            runCatching { process.destroyForcibly() }
          }
          break
        }
        if (browserPid != null &&
          nowNanos - lastBrowserStorageCheckNanos >= TimeUnit.SECONDS.toNanos(5)
        ) {
          lastBrowserStorageCheckNanos = nowNanos
          val used = browserInstallBytes(context) + browserProfileBytes(context)
          val max = browserStorageLimitMiB(context).toLong() * 1024L * 1024L
          if (used > max) {
            lastProcessUsage?.pids.orEmpty().asReversed().forEach { pid ->
              runCatching { android.os.Process.killProcess(pid) }
            }
            runCatching {
              File(browserDirectory(context), "storage-limit.txt")
                .writeText("Browser stopped: storage budget exceeded ($used bytes > $max bytes).\n")
            }
            applySessionLimits(context, session, false)
          }
        }
        try {
          Thread.sleep(250)
        } catch (_: InterruptedException) {
          break
        }
      }
    }, "BoxLinuxMemoryGuard").apply {
      isDaemon = true
      start()
    }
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
    return session
  }

  private fun closeShellLocked() {
    val session = shellSession
    if (session == null) {
      serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
      serviceContext = null
      return
    }
    shellSession = null
    val browserPid = serviceContext?.let(::browserProcessPid)
    val pids = processTreeUsage(listOfNotNull(session.process.pid().toInt(), browserPid))
      ?.pids.orEmpty()
    runCatching { session.writer.close() }
    if (session.cgroupDirectory != null) {
      writeControl(File(session.cgroupDirectory, "cgroup.kill"), "1")
    }
    killProcessTree(session.process, pids)
    destroySandboxCgroup(session.cgroupDirectory)
    serviceContext?.let { runCatching { LinuxSandboxForegroundService.stop(it) } }
    serviceContext = null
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
