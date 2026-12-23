import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.io.File

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.composeHotReload)
}

repositories {
    // 阿里云镜像仓库
//    maven { url = uri("https://maven.aliyun.com/repository/public/") }
//    maven { url = uri("https://maven.aliyun.com/repository/central/") }
//    maven { url = uri("https://maven.aliyun.com/repository/google/") }

    // 保留官方仓库作为后备
    mavenCentral()
    google()
}

kotlin {
    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.lifecycle.runtimeCompose)
            implementation(projects.shared)

            // Jsoup：用于解析 HTML 网页内容
            implementation("org.jsoup:jsoup:1.15.4")

            // Ktor Client：Kotlin 官方出品，用于发送网络请求（类似 HttpClient）
            implementation("io.ktor:ktor-client-core:2.3.0")
            implementation("io.ktor:ktor-client-cio:2.3.0") // 使用 CIO 引擎
            implementation("org.slf4j:slf4j-simple:2.0.7") // 添加 ktor 依赖

            // 协程支持
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")

            // Playwright 核心库
            implementation("com.microsoft.playwright:playwright:1.45.0")

            // Markdown库核心渲染库
            implementation("com.mikepenz:multiplatform-markdown-renderer:0.40.2")

            //  Markdown 里有图片，建议配合 Coil3 使用（KMP 官方推荐的图片库）
            implementation("com.mikepenz:multiplatform-markdown-renderer-coil3:0.40.2")

            // Material 3 适配库 (必须添加这个，否则找不到 markdownColor() 等方法)
            implementation("com.mikepenz:multiplatform-markdown-renderer-m3:0.40.2")
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
        jvmMain.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutinesSwing)


        }
    }
}


// ── 随安装包分发的浏览器内核 ────────────────────────────────
// 打包任务会自动下载当前平台的 Chromium 到 build/bundled-browsers，
// 再作为 app resources 复制到安装包的 resources/browsers 下。
// 跳过内置可用 -PbundleBrowser=false（此时运行时使用已下载内核或系统浏览器）。
val playwrightCli by configurations.creating
dependencies {
    playwrightCli("com.microsoft.playwright:playwright:1.45.0")
}

val bundleBrowser = providers.gradleProperty("bundleBrowser")
    .map { it.equals("true", ignoreCase = true) || it == "1" }
    .orElse(true)
val bundledBrowsersDir = layout.buildDirectory.dir("bundled-browsers")
val appResourcesDir = layout.buildDirectory.dir("appResources")

val downloadBundledBrowser = tasks.register<JavaExec>("downloadBundledBrowser") {
    group = "distribution"
    description = "Download Chromium for bundling into the native distribution"
    classpath = playwrightCli
    mainClass.set("com.microsoft.playwright.CLI")
    args("install", "chromium")
    val outputDir = bundledBrowsersDir.get().asFile
    outputDir.mkdirs()
    environment("PLAYWRIGHT_BROWSERS_PATH", outputDir.absolutePath)
    environment.remove("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD")
    providers.gradleProperty("playwrightDownloadHost").orNull?.let {
        environment("PLAYWRIGHT_DOWNLOAD_HOST", it)
    }
    outputs.dir(bundledBrowsersDir)
}

val prepareBundledBrowserResources = tasks.register<Sync>("prepareBundledBrowserResources") {
    group = "distribution"
    description = "Copy bundled browsers into Compose application resources"
    dependsOn(downloadBundledBrowser)
    into(appResourcesDir)
    from(bundledBrowsersDir) {
        // Compose 只识别 appResourcesRootDir 下的 common / <os> / <os>-<arch> 子目录
        into("common/browsers")
        include("chromium-*/**", "ffmpeg-*/**")
    }
}

if (bundleBrowser.get()) {
    // Compose 自带的 prepareAppResources 负责从 appResourcesRootDir/common 拷贝到打包临时目录，
    // 必须先于它把浏览器内核放进 common/browsers。
    tasks.matching { it.name == "prepareAppResources" }.configureEach {
        dependsOn(prepareBundledBrowserResources)
    }
    tasks.configureEach {
        if (name.matches(Regex("^(create|package).*(Distributable|DistributionForCurrentOS|Msi|Exe|Dmg|Deb)$"))) {
            dependsOn(prepareBundledBrowserResources)
        }
    }
}

compose.desktop {
    application {
        mainClass = "org.example.project.MainKt"

        nativeDistributions {
            // jdk.zipfs       — Playwright driver ZIP extraction (ZipFileSystem NIO API)
            // jdk.crypto.ec   — TLS elliptic-curve ciphers (HTTPS downloads)
            // jdk.charsets    — GBK charset for Windows subprocess output
            // java.management — JVM management API
            // jdk.unsupported — sun.misc.Unsafe; required by Playwright's internal
            //                   libraries (Netty, Agrona). Without this the Driver
            //                   class fails to initialise, producing "Failed to create driver".
            // jdk.crypto.mscapi — Windows system certificate store for HTTPS; without
            //                     this the download subprocess may reject valid HTTPS certs.
            //                     Only exists on Windows JDKs, so add it conditionally.
            // java.logging    — Playwright's internal logger uses java.util.logging.
            val requiredModules = mutableListOf(
                "jdk.zipfs",
                "jdk.crypto.ec",
                "jdk.charsets",
                "java.management",
                "jdk.unsupported",
                "java.logging"
            )
            if (System.getProperty("os.name").lowercase().contains("win")) {
                requiredModules.add("jdk.crypto.mscapi")
            }
            modules(*requiredModules.toTypedArray())

            // 将构建时准备好的 Chromium 内核随安装包一起分发，
            // 打包后无需联网下载即可直接使用。
            appResourcesRootDir.set(appResourcesDir)

            // In this order: Dmg, Msi, Exe, Deb
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Deb)
            packageName = "AutoFill"
            packageVersion = "1.0.5"

            buildTypes.release.proguard {
                configurationFiles.from(project.file("proguard-rules.pro"))
                isEnabled.set(true)
                obfuscate.set(false) // keep shrinking, disable obfuscation to prevent reflection breakage
            }

            linux {
                iconFile.set(project.file("../icons/AutoFill.png"))
                shortcut = true
            }
            windows {
                iconFile.set(project.file("../icons/AutoFill.ico"))
                menuGroup = "MyKMPApp"
                shortcut = true
            }
            macOS {
                iconFile.set(project.file("../icons/AutoFill.icns"))
                bundleID = "com.example.project"
            }
        }
    }
}
