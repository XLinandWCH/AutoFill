package org.example.project

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import kotlin.system.exitProcess

fun main(args: Array<String>) {

    // 初始化 Playwright 环境
    other.initPlaywrightSystemProperties()

    // 诊断入口：AutoFill.exe --check-browser
    // 用于打包后快速确认内置/已下载/系统浏览器是否真的可启动。
    if (args.contains("--check-browser")) {
        runBrowserSelfCheck()
        return
    }

    // 自动检查并下载浏览器内核
    other.BrowserManager.startBackgroundCheckAndDownload()
    
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "AutoFill",
            state = WindowState(height = 640.dp, width = 960.dp),
            icon = painterResource("drawables/AutoFill.png")


        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF222222))
            ) {

                App()
            }



        }
    }
}

private fun runBrowserSelfCheck() {
    val resultFile = java.io.File(System.getProperty("java.io.tmpdir"), "autofill-browser-check.log")
    val lines = mutableListOf<String>()
    fun record(line: String) {
        lines += line
        println(line)
    }
    try {
        val target = other.BrowserManager.resolveLaunchTarget()
        record("TARGET_KIND=${target?.kind}")
        record("TARGET_EXE=${target?.executable?.absolutePath}")
        if (target == null) {
            record("BROWSER_CHECK=FAIL reason=no-browser-available")
            resultFile.writeText(lines.joinToString("\n"))
            exitProcess(1)
        }
        other.BrowserManager.createPlaywright().use { pw ->
            val browser = pw.chromium().launch(other.BrowserManager.createLaunchOptions(true))
            val page = browser.newPage()
            page.setContent("<h1>browser-ok</h1>")
            val text = page.textContent("h1")
            browser.close()
            if (text == "browser-ok") {
                record("BROWSER_CHECK=OK")
                resultFile.writeText(lines.joinToString("\n"))
                exitProcess(0)
            }
        }
        record("BROWSER_CHECK=FAIL reason=unexpected-content")
        resultFile.writeText(lines.joinToString("\n"))
        exitProcess(1)
    } catch (t: Throwable) {
        val rootCause = generateSequence(t) { it.cause }.last()
        record("BROWSER_CHECK=FAIL error=${rootCause.message}")
        resultFile.writeText(lines.joinToString("\n"))
        t.printStackTrace()
        exitProcess(1)
    }
}