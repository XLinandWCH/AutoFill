package other

import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Playwright
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 统一管理 Playwright 浏览器内核。
 *
 * 打包发布版最容易出问题的三个点：
 *  1. 依赖反射向 ProcessEnvironment 注入 PLAYWRIGHT_BROWSERS_PATH —— jlink 运行时默认不允许，
 *     导致“下载到了 A 目录，启动却去 B 目录找”。这里改为通过 CreateOptions.setEnv 显式传递，
 *     既不依赖反射，也不依赖 --add-opens。
 *  2. 只判断 chromium-* 目录是否存在 —— 半截下载、旧版本目录都会误判“已就绪”。
 *     这里精确校验 Playwright 当前版本要求的 chromium 版本以及真实可执行文件。
 *  3. 发布包在无网络/下载失败时完全不可用 —— 现在按以下顺序自动选择：
 *      应用内置内核 -> 已下载内核 -> 系统 Chrome/Edge/Chromium -> 联网下载。
 *
 * 下载方式优先使用 Playwright 驱动里自带的 Node 运行时，
 * 不再依赖 jlink 运行时中的 java.exe 或系统安装的 Java/Node。
 */
object BrowserManager {

    data class BrowserTarget(
        val kind: Kind,
        val rootDir: File,
        val executable: File
    ) {
        enum class Kind { BUNDLED, DOWNLOADED, SYSTEM }
    }

    private const val FALLBACK_CHROMIUM_REVISION = "1124"

    val showDialog = MutableStateFlow(false)
    val isDownloading = MutableStateFlow(false)
    val isBrowserReady = MutableStateFlow(false)
    val downloadLogs = MutableStateFlow<List<String>>(emptyList())
    val activeBrowserDescription = MutableStateFlow("")

    private val isWindows: Boolean
        get() = System.getProperty("os.name").orEmpty().lowercase().contains("win")

    private val isMac: Boolean
        get() = System.getProperty("os.name").orEmpty().lowercase().contains("mac")

    private val downloadInProgress = AtomicBoolean(false)
    private val logLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 可写的 Chromium 下载目录（保留原有的 Public\AutoFill\browsers 位置）。 */
    val BROWSERS_PATH: String by lazy { resolveWritableBrowsersPath() }

    /** 当前实际会被启动使用的浏览器路径（用于界面展示）。 */
    val activeBrowserPath: String
        get() = resolveLaunchTarget()?.let { target ->
            if (target.kind == BrowserTarget.Kind.SYSTEM) target.executable.absolutePath else target.rootDir.absolutePath
        } ?: BROWSERS_PATH

    /** 启动时调用：检测可用浏览器，没有则自动准备（优先使用系统浏览器或内置内核）。 */
    fun startBackgroundCheckAndDownload() {
        scope.launch {
            val target = resolveLaunchTarget()
            if (target != null) {
                markReady(target)
                if (target.kind == BrowserTarget.Kind.SYSTEM) {
                    addLog("✅ 检测到系统浏览器，将直接使用（无需下载内核）")
                    addLog("   ${target.executable.absolutePath}")
                } else {
                    addLog("✅ 浏览器内核已就绪（${kindLabel(target.kind)}）")
                    addLog("   ${target.executable.absolutePath}")
                }
                return@launch
            }

            addLog("未找到可用的浏览器内核，开始自动准备 Chromium...")
            if (!downloadInProgress.compareAndSet(false, true)) return@launch
            try {
                prepareChromium()
            } finally {
                downloadInProgress.set(false)
                isDownloading.value = false
            }
        }
    }

    /** 用户点击“重新下载/点击下载”时调用于后台线程。 */
    fun retryDownload() {
        if (!downloadInProgress.compareAndSet(false, true)) return
        scope.launch {
            try {
                isBrowserReady.value = false
                addLog("── 开始重新准备 Chromium 内核 ──")
                prepareChromium()
            } finally {
                downloadInProgress.set(false)
                isDownloading.value = false
            }
        }
    }

    /**
     * 创建 Playwright 实例。所有启动入口都必须使用这个方法，
     * 这样打包后也不会再出现“找不到刚下载的内核”的问题。
     */
    fun createPlaywright(): Playwright {
        val target = resolveLaunchTarget()
        val env = LinkedHashMap<String, String>()
        env["PLAYWRIGHT_BROWSERS_PATH"] = when {
            target != null && target.kind != BrowserTarget.Kind.SYSTEM -> target.rootDir.absolutePath
            else -> BROWSERS_PATH
        }
        // 浏览器准备由本类负责，避免 Playwright 驱动在启动时偷偷联网下载并阻塞 10 分钟。
        env["PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD"] = "1"
        return Playwright.create(Playwright.CreateOptions().setEnv(env))
    }

    /** 统一的 Chromium 启动参数；系统浏览器兜底时显式指定可执行文件。 */
    fun createLaunchOptions(headless: Boolean): BrowserType.LaunchOptions {
        val options = BrowserType.LaunchOptions()
            .setHeadless(headless)
            .setArgs(
                listOf(
                    "--disable-extensions",
                    "--disable-component-update",
                    "--mute-audio",
                    "--no-sandbox",
                    "--disable-setuid-sandbox",
                    "--disable-gpu",
                    "--disable-dev-shm-usage"
                )
            )
        val target = resolveLaunchTarget()
        if (target != null && target.kind == BrowserTarget.Kind.SYSTEM) {
            options.setExecutablePath(target.executable.toPath())
        }
        return options
    }

    /** 查找当前可用的浏览器：内置内核 > 已下载内核 > 系统浏览器。 */
    fun resolveLaunchTarget(): BrowserTarget? {
        findValidKernel(bundledBrowsersRoot(), BrowserTarget.Kind.BUNDLED)?.let { return it }
        findValidKernel(File(BROWSERS_PATH), BrowserTarget.Kind.DOWNLOADED)?.let { return it }
        findValidKernel(defaultPlaywrightRoot(), BrowserTarget.Kind.DOWNLOADED)?.let { return it }

        val systemBrowser = findSystemBrowser() ?: return null
        return BrowserTarget(
            kind = BrowserTarget.Kind.SYSTEM,
            rootDir = systemBrowser.parentFile ?: File("."),
            executable = systemBrowser
        )
    }

    /** 文件系统精确校验：要求当前 Playwright 版本的 chromium 目录和可执行文件都存在。 */
    fun checkBrowserExists(): Boolean {
        return findValidKernel(bundledBrowsersRoot(), BrowserTarget.Kind.BUNDLED) != null ||
            findValidKernel(File(BROWSERS_PATH), BrowserTarget.Kind.DOWNLOADED) != null ||
            findValidKernel(defaultPlaywrightRoot(), BrowserTarget.Kind.DOWNLOADED) != null
    }

    private fun kindLabel(kind: BrowserTarget.Kind): String = when (kind) {
        BrowserTarget.Kind.BUNDLED -> "应用内置 Chromium"
        BrowserTarget.Kind.DOWNLOADED -> "已下载 Chromium"
        BrowserTarget.Kind.SYSTEM -> "系统浏览器"
    }

    private fun markReady(target: BrowserTarget) {
        isBrowserReady.value = true
        activeBrowserDescription.value = buildString {
            append(kindLabel(target.kind))
            append(": ")
            append(target.executable.absolutePath)
        }
    }

    private fun prepareChromium() {
        isDownloading.value = true
        try {
            val targetDir = File(BROWSERS_PATH)
            targetDir.mkdirs()
            addLog("内核目录: $BROWSERS_PATH")
            addLog("所需版本: chromium-$requiredChromiumRevision")

            findValidKernel(targetDir, BrowserTarget.Kind.DOWNLOADED)?.let {
                // 已有有效内核（例如用户重试时已下载完成）
                markReady(it)
                addLog("✅ Chromium 内核已就绪: ${it.executable.absolutePath}")
                return
            }

            var success = downloadViaNodeDriver()
            if (!success) {
                addLog("内置驱动方式未成功，尝试通过 Java 子进程调用 Playwright CLI...")
                success = downloadViaProcessBuilder()
            }
            if (!success) {
                addLog("子进程方式未成功，尝试系统 npx...")
                success = downloadViaNpx()
            }

            if (!success) {
                addLog("❌ Chromium 内核自动下载失败。")
                fallbackToSystemBrowserOrFail()
            }
        } catch (t: Throwable) {
            val rootCause = generateSequence(t) { it.cause }.last()
            addLog("❌ 准备浏览器内核时出错: ${rootCause.message ?: t.javaClass.simpleName}")
            t.printStackTrace()
            fallbackToSystemBrowserOrFail()
        }
    }

    private fun fallbackToSystemBrowserOrFail() {
        val systemBrowser = findSystemBrowser()
        if (systemBrowser != null) {
            val target = BrowserTarget(
                kind = BrowserTarget.Kind.SYSTEM,
                rootDir = systemBrowser.parentFile ?: File("."),
                executable = systemBrowser
            )
            markReady(target)
            addLog("⚠️ Chromium 内核不可用，已切换为系统浏览器，自动化功能仍可使用:")
            addLog("   ${systemBrowser.absolutePath}")
        } else {
            isBrowserReady.value = false
            addLog("请检查网络后点击“重新下载”，或安装 Chrome / Edge 浏览器后重试。")
        }
    }

    // ──────────────────────────────────────────────
    // 内核位置与版本校验
    // ──────────────────────────────────────────────

    private fun resolveWritableBrowsersPath(): String {
        val override = System.getProperty("autofill.browsers.path")?.takeIf { it.isNotBlank() }
            ?: System.getenv("AUTOFILL_BROWSERS_PATH")
        if (!override.isNullOrBlank()) {
            val dir = File(override)
            if (ensureWritable(dir)) return dir.absolutePath
        }

        val home = System.getProperty("user.home").orEmpty()
        val primary = when {
            isWindows -> {
                val publicDir = System.getenv("PUBLIC")?.takeIf { it.isNotBlank() } ?: "C:\\Users\\Public"
                File(publicDir, "AutoFill/browsers")
            }
            isMac -> File(home, "Library/Caches/AutoFill/browsers")
            else -> File(home, ".cache/AutoFill/browsers")
        }
        if (ensureWritable(primary)) return primary.absolutePath

        val fallback = File(home, ".autofill/browsers")
        ensureWritable(fallback)
        return fallback.absolutePath
    }

    private fun ensureWritable(dir: File): Boolean {
        return try {
            dir.mkdirs()
            if (!dir.isDirectory) return false
            val probe = File(dir, ".write-test-${System.nanoTime()}")
            probe.writeText("ok")
            probe.delete()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun bundledBrowsersRoot(): File? {
        val resourcesDir = System.getProperty("compose.application.resources.dir")
        if (resourcesDir.isNullOrBlank()) return null
        return File(resourcesDir, "browsers").takeIf { it.isDirectory }
    }

    private fun defaultPlaywrightRoot(): File {
        val localAppData = System.getenv("LOCALAPPDATA")
        return when {
            isWindows && !localAppData.isNullOrBlank() -> File(localAppData, "ms-playwright")
            isMac -> File(System.getProperty("user.home").orEmpty(), "Library/Caches/ms-playwright")
            else -> File(System.getProperty("user.home").orEmpty(), ".cache/ms-playwright")
        }
    }

    private val requiredChromiumRevision: String by lazy {
        val platformDir = when {
            isWindows -> "win32_x64"
            isMac -> if (System.getProperty("os.arch").orEmpty().lowercase().contains("aarch64")) "mac-arm64" else "mac"
            else -> if (System.getProperty("os.arch").orEmpty().lowercase().contains("aarch64")) "linux-arm64" else "linux"
        }
        val browsersJson = runCatching {
            Playwright::class.java.classLoader
                ?.getResourceAsStream("driver/$platformDir/package/browsers.json")
                ?.bufferedReader()
                ?.use { it.readText() }
        }.getOrNull()
        val revision = browsersJson?.let {
            Regex("\"name\"\\s*:\\s*\"chromium\"[\\s\\S]*?\"revision\"\\s*:\\s*\"(\\d+)\"")
                .find(it)
                ?.groupValues
                ?.getOrNull(1)
        }
        revision ?: FALLBACK_CHROMIUM_REVISION
    }

    private fun findValidKernel(root: File?, kind: BrowserTarget.Kind): BrowserTarget? {
        if (root == null || !root.isDirectory) return null
        val kernelDir = File(root, "chromium-$requiredChromiumRevision")
        val executable = chromiumExecutable(kernelDir) ?: return null
        return BrowserTarget(kind, root, executable)
    }

    private fun chromiumExecutable(kernelDir: File): File? {
        if (!kernelDir.isDirectory) return null
        val relativeCandidates = when {
            isWindows -> listOf(
                "chrome-win/chrome.exe",
                "chrome-win64/chrome.exe"
            )
            isMac -> listOf(
                "chrome-mac/Chromium.app/Contents/MacOS/Chromium",
                "chrome-mac-arm64/Chromium.app/Contents/MacOS/Chromium",
                "chrome-mac-x64/Chromium.app/Contents/MacOS/Chromium"
            )
            else -> listOf(
                "chrome-linux/chrome",
                "chrome-linux64/chrome"
            )
        }
        return relativeCandidates
            .asSequence()
            .map { File(kernelDir, it) }
            .firstOrNull { it.isFile }
    }

    private fun findSystemBrowser(): File? {
        val candidates = mutableListOf<File>()
        if (isWindows) {
            val roots = listOfNotNull(
                System.getenv("ProgramFiles"),
                System.getenv("PROGRAMFILES(X86)"),
                System.getenv("PROGRAMW6432"),
                System.getenv("LOCALAPPDATA")
            ).distinct()
            roots.forEach { root ->
                candidates += File(root, "Google/Chrome/Application/chrome.exe")
                candidates += File(root, "Microsoft/Edge/Application/msedge.exe")
                candidates += File(root, "Chromium/Application/chrome.exe")
            }
        } else if (isMac) {
            val home = System.getProperty("user.home").orEmpty()
            listOf("/Applications", "$home/Applications").forEach { root ->
                candidates += File(root, "Google Chrome.app/Contents/MacOS/Google Chrome")
                candidates += File(root, "Microsoft Edge.app/Contents/MacOS/Microsoft Edge")
                candidates += File(root, "Chromium.app/Contents/MacOS/Chromium")
            }
        } else {
            listOf(
                "/usr/bin/google-chrome",
                "/usr/bin/google-chrome-stable",
                "/usr/bin/chromium",
                "/usr/bin/chromium-browser",
                "/usr/bin/microsoft-edge",
                "/usr/bin/microsoft-edge-stable",
                "/snap/bin/chromium"
            ).forEach { candidates += File(it) }
        }
        return candidates.firstOrNull { it.isFile }
    }

    // ──────────────────────────────────────────────
    // 下载实现
    // ──────────────────────────────────────────────

    private data class DownloadSource(val label: String, val host: String?)

    private fun downloadSources(): List<DownloadSource> = listOf(
        DownloadSource("Playwright 官方源", null),
        DownloadSource("npmmirror 国内镜像", "https://npmmirror.com/mirrors/playwright"),
        DownloadSource("Microsoft CDN", "https://playwright.download.prss.microsoft.com/dbazure/download/playwright")
    )

    /**
     * 首选：使用 Playwright 驱动包自带的 node + cli.js 下载。
     * 不依赖系统 Java / Node / PATH，也不受 jlink 运行时缺少 java.exe 影响。
     */
    private fun downloadViaNodeDriver(): Boolean {
        try {
            // 触发驱动解压；skip 标记保证不会在这里自动联网
            Playwright.create(
                Playwright.CreateOptions().setEnv(
                    mapOf(
                        "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD" to "1",
                        "PLAYWRIGHT_BROWSERS_PATH" to BROWSERS_PATH
                    )
                )
            ).use { }
        } catch (t: Throwable) {
            val rootCause = generateSequence(t) { it.cause }.last()
            addLog("内置驱动初始化失败: ${rootCause.message ?: t.javaClass.simpleName}")
            return false
        }

        val driverDir = findExtractedDriverDir()
        if (driverDir == null) {
            addLog("未找到已解压的 Playwright 驱动目录")
            return false
        }
        val node = listOf("node.exe", "node")
            .map { File(driverDir, it) }
            .firstOrNull { it.isFile }
        val cli = File(driverDir, "package/cli.js")
        if (node == null || !cli.isFile) {
            addLog("Playwright 驱动缺少 Node 运行时或 cli.js: ${driverDir.absolutePath}")
            return false
        }

        addLog("使用内置 Node 驱动: ${node.absolutePath}")
        for (source in downloadSources()) {
            cleanupIncompleteKernel()
            addLog("尝试下载 Chromium（${source.label}）...")
            val command = listOf(node.absolutePath, cli.absolutePath, "install", "chromium")
            val exitCode = runProcess(command, source, timeoutMinutes = 15)
            addLog("下载进程退出码: $exitCode")
            if (verifyAndFinalize("内置驱动 / ${source.label}")) return true
        }
        return false
    }

    /** 备选：启动子进程执行 java -cp ... com.microsoft.playwright.CLI install chromium。 */
    private fun downloadViaProcessBuilder(): Boolean {
        val javaExecutable = findJavaExecutable() ?: run {
            addLog("未找到可用的 java 可执行文件，跳过子进程方式")
            return false
        }
        val classpath = findPlaywrightClasspath() ?: run {
            addLog("未构建出包含 Playwright 的 classpath，跳过子进程方式")
            return false
        }

        addLog("使用 Java 子进程: ${javaExecutable.absolutePath}")
        for (source in downloadSources()) {
            cleanupIncompleteKernel()
            addLog("尝试下载 Chromium（${source.label}）...")
            val command = listOf(
                javaExecutable.absolutePath,
                "-Dplaywright.driver.tmpdir=${File(BROWSERS_PATH, ".driver").absolutePath}",
                "-cp",
                classpath,
                "com.microsoft.playwright.CLI",
                "install",
                "chromium"
            )
            val exitCode = runProcess(command, source, timeoutMinutes = 15)
            addLog("下载进程退出码: $exitCode")
            if (verifyAndFinalize("Java 子进程 / ${source.label}")) return true
        }
        return false
    }

    /** 最后兜底：调用系统 npx（仅开发机/已安装 Node 的环境可能命中）。 */
    private fun downloadViaNpx(): Boolean {
        val npx = findOnPath(if (isWindows) "npx.cmd" else "npx") ?: run {
            addLog("系统未安装 npx，跳过 npx 方式")
            return false
        }
        addLog("使用系统 npx: ${npx.absolutePath}")
        for (source in downloadSources()) {
            cleanupIncompleteKernel()
            addLog("尝试下载 Chromium（${source.label}）...")
            val command = if (isWindows) {
                listOf("cmd.exe", "/c", npx.absolutePath, "playwright", "install", "chromium")
            } else {
                listOf(npx.absolutePath, "playwright", "install", "chromium")
            }
            val exitCode = runProcess(command, source, timeoutMinutes = 15)
            addLog("下载进程退出码: $exitCode")
            if (verifyAndFinalize("npx / ${source.label}")) return true
        }
        return false
    }

    private fun runProcess(command: List<String>, source: DownloadSource, timeoutMinutes: Long): Int {
        val pb = ProcessBuilder(command)
        pb.directory(File(System.getProperty("java.io.tmpdir")))
        pb.redirectErrorStream(true)
        val env = pb.environment()
        env["PLAYWRIGHT_BROWSERS_PATH"] = BROWSERS_PATH
        env.remove("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD")
        if (source.host != null) {
            env["PLAYWRIGHT_DOWNLOAD_HOST"] = source.host
        } else {
            env.remove("PLAYWRIGHT_DOWNLOAD_HOST")
        }

        val process = pb.start()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val text = line.trim()
                        if (text.isNotEmpty()) addLog(text.take(300))
                    }
                }
            } catch (_: Throwable) {
                // 进程被终止时忽略管道关闭异常
            }
        }.apply {
            isDaemon = true
            name = "browser-download-log"
            start()
        }

        val finished = process.waitFor(timeoutMinutes, TimeUnit.MINUTES)
        if (!finished) {
            process.destroyForcibly()
            addLog("⏱ 下载超时，已终止进程")
        }
        reader.join(2000)
        return if (finished) process.exitValue() else -1
    }

    private fun verifyAndFinalize(source: String): Boolean {
        val target = findValidKernel(File(BROWSERS_PATH), BrowserTarget.Kind.DOWNLOADED)
        if (target != null) {
            markReady(target)
            addLog("✅ Chromium 内核下载成功！（来源: $source）")
            addLog("   可执行文件: ${target.executable.absolutePath}")
            return true
        }
        addLog("❌ 下载结束但未检测到有效的 chromium-$requiredChromiumRevision 可执行文件")
        return false
    }

    private fun cleanupIncompleteKernel() {
        val kernelDir = File(BROWSERS_PATH, "chromium-$requiredChromiumRevision")
        if (kernelDir.exists() && chromiumExecutable(kernelDir) == null) {
            addLog("清理未完成的下载目录: ${kernelDir.absolutePath}")
            runCatching { kernelDir.deleteRecursively() }
        }
    }

    private fun findExtractedDriverDir(): File? {
        val roots = listOfNotNull(
            System.getProperty("playwright.driver.tmpdir")?.takeIf { it.isNotBlank() }?.let(::File),
            File(System.getProperty("java.io.tmpdir"))
        )
        val candidates = mutableListOf<File>()
        roots.forEach { root ->
            if (!root.isDirectory) return@forEach
            candidates += root
            root.listFiles()?.forEach { child ->
                if (child.isDirectory) {
                    candidates += child
                    child.listFiles()?.forEach { sub ->
                        if (sub.isDirectory) candidates += sub
                    }
                }
            }
        }
        return candidates
            .filter { dir ->
                val cli = File(dir, "package/cli.js")
                val node = File(dir, "node.exe").takeIf { it.isFile }
                    ?: File(dir, "node").takeIf { it.isFile }
                cli.isFile && node != null
            }
            .maxByOrNull { File(it, "package/cli.js").lastModified() }
    }

    private fun findJavaExecutable(): File? {
        val binDir = File(System.getProperty("java.home"), "bin")
        val exe = listOf("java.exe", "java").map { File(binDir, it) }.firstOrNull { it.isFile }
        if (exe != null) return exe
        // jlink/jpackage 运行时可能裁剪了 bin/java，尝试在运行时目录中查找
        return File(System.getProperty("java.home")).walkTopDown()
            .maxDepth(4)
            .firstOrNull { it.isFile && (it.name == "java.exe" || it.name == "java") }
    }

    private fun findOnPath(name: String): File? {
        val path = System.getenv("PATH") ?: return null
        return path.split(File.pathSeparator)
            .asSequence()
            .filter { it.isNotBlank() }
            .map { File(it, name) }
            .firstOrNull { it.isFile }
    }

    private fun findPlaywrightClasspath(): String? {
        val candidates = mutableListOf<String>()
        System.getProperty("java.class.path")
            ?.takeIf { it.isNotBlank() && it != "." }
            ?.let { candidates += it }

        runCatching {
            val codeSource = BrowserManager::class.java.protectionDomain?.codeSource?.location
            val jarFile = codeSource?.let { File(it.toURI()) }
            if (jarFile != null && jarFile.isFile) {
                candidates += buildClasspathFromDir(jarFile.parentFile)
            }
        }

        runCatching {
            val resourcesDir = System.getProperty("compose.application.resources.dir")
            if (!resourcesDir.isNullOrBlank()) {
                val base = File(resourcesDir).parentFile
                listOfNotNull(
                    base?.let { File(it, "app") },
                    base?.parentFile?.let { File(it, "app") },
                    File(System.getProperty("user.dir"), "app")
                ).forEach { dir ->
                    if (dir.isDirectory) candidates += buildClasspathFromDir(dir)
                }
            }
        }

        val valid = candidates
            .distinct()
            .filter { classpath ->
                classpath.split(File.pathSeparator).any { entry ->
                    val file = File(entry)
                    file.isFile && file.name.contains("playwright", ignoreCase = true)
                }
            }
        return valid.firstOrNull() ?: candidates.firstOrNull()
    }

    private fun buildClasspathFromDir(dir: File?): String {
        if (dir == null || !dir.isDirectory) return ""
        return dir.listFiles()
            ?.filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
            ?.joinToString(File.pathSeparator) { it.absolutePath }
            .orEmpty()
    }

    private fun addLog(message: String) {
        synchronized(logLock) {
            val list = downloadLogs.value.toMutableList()
            list.add(message)
            while (list.size > 500) list.removeAt(0)
            downloadLogs.value = list
        }
    }
}
