package other

import java.io.File

/**
 * Called once at JVM startup (before any Playwright class is touched).
 *
 * 只设置 Playwright 的驱动临时目录，不再通过反射修改 java.lang.ProcessEnvironment。
 * 反射注入在 jlink/jpackage 打包后的运行时中默认会被强封装拦截，
 * 这正是此前“下载到了目录但启动时识别不了”的主要原因。
 * 浏览器路径统一通过 Playwright.CreateOptions.setEnv 传给驱动进程。
 */
fun initPlaywrightSystemProperties() {
    try {
        val driverRoot = File(BrowserManager.BROWSERS_PATH, ".driver")
        driverRoot.mkdirs()

        // 清理多天前崩溃残留的驱动解压目录，避免不断占用几十 MB 空间；
        // 不删除最近目录，防止误伤同时运行的另一个 AutoFill 实例。
        val expireBefore = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        driverRoot.listFiles()?.forEach { child ->
            if (child.isDirectory &&
                child.name.startsWith("playwright-java-") &&
                child.lastModified() < expireBefore
            ) {
                runCatching { child.deleteRecursively() }
            }
        }

        System.setProperty("playwright.driver.tmpdir", driverRoot.absolutePath)
        println("[AutoFill] Playwright driver tmpdir: ${driverRoot.absolutePath}")
    } catch (t: Throwable) {
        println("[AutoFill] Failed to configure Playwright driver tmpdir: ${t.message}")
    }
}
