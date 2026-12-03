import org.gradle.api.tasks.PathSensitivity

plugins { id("com.android.application"); kotlin("android") }

val forkRelease = providers.gradleProperty("ledgerFork").orNull == "true"
val ledgerAbi = providers.gradleProperty("ledgerAbi").getOrElse("arm64-v8a")
require(ledgerAbi in listOf("arm64-v8a", "x86_64")) { "Unsupported ledger ABI" }

// 关于页的更新日志与发布脚本共用 .github/FORK_RELEASE_NOTES.md，只取当前版本小节。
// 用 fileContents 声明文件输入，配置缓存能正确跟踪发行说明的变化。
val releaseNotesText = providers.fileContents(
    rootProject.layout.projectDirectory.file(".github/FORK_RELEASE_NOTES.md")
).asText

fun releaseNotesLiteral(version: String): String {
    val lines = releaseNotesText.orNull?.lines() ?: return "\"\""
    val start = lines.indexOfFirst { it.trim() == "## 花有谱 $version" }
    if (start < 0) return "\"\""
    // 标题和条目之间通常空一行，从第一条列表项开始，遇到空行结束。
    val section = lines.drop(start + 1)
    val first = section.indexOfFirst { it.startsWith("- ") }
    if (first < 0) return "\"\""
    val notes = section.drop(first).takeWhile { it.startsWith("- ") }
        .map { it.removePrefix("- ").replace("**", "").replace(Regex("\\s+"), " ").trim() }
        .filter { it.isNotEmpty() }
        .take(6)
        .map { it.take(120) }
    // 条目用 Java 的 \u001F 转义连接，运行时再切开；引号和反斜杠需转义才能成为合法字面量。
    val body = notes.joinToString("\\u001F") { it.replace("\\", "\\\\").replace("\"", "\\\"") }
    return "\"$body\""
}

val webProtectionDirectory = rootProject.layout.projectDirectory.dir("tools/web-protection")
val installReleaseWebTools by tasks.registering(Exec::class) {
    description = "Installs the locked, build-time-only JavaScript protection tool."
    inputs.files(webProtectionDirectory.file("package.json"), webProtectionDirectory.file("package-lock.json"))
    outputs.dir(webProtectionDirectory.dir("node_modules"))
    workingDir(webProtectionDirectory)
    if (System.getProperty("os.name").startsWith("Windows")) {
        commandLine("cmd", "/c", "npm.cmd", "ci", "--ignore-scripts", "--no-audit", "--no-fund")
    } else {
        commandLine("npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund")
    }
}

abstract class PrepareLedgerAssets : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceAssets: DirectoryProperty
    @get:Internal
    abstract val protectionTools: DirectoryProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val protectionSources: ConfigurableFileCollection
    @get:Input abstract val protectJavaScript: Property<Boolean>
    @get:Input abstract val targetAbi: Property<String>
    @get:Input abstract val runtimeCoordinates: ListProperty<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val v6Inputs: ConfigurableFileCollection
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction fun prepare() {
        project.exec {
            commandLine("node", protectionTools.file("prepare-assets.cjs").get().asFile.absolutePath,
                sourceAssets.get().asFile.absolutePath, outputDirectory.get().asFile.absolutePath,
                if (protectJavaScript.get()) "release" else "debug")
        }
        run {
            val coordinates = temporaryDir.resolve("coordinates.txt")
            coordinates.writeText(runtimeCoordinates.get().joinToString("\n"))
            project.exec {
                commandLine(project.providers.gradleProperty("ledgerPython").getOrElse("python"),
                    project.rootProject.file("scripts/prepare-ledger-v6-assets.py"),
                    "--output", outputDirectory.get().asFile, "--abi", targetAbi.get(), "--coordinates", coordinates)
            }
        }
    }
}
android {
    namespace = "net.ankio.ledger"
    compileSdk = 36
    // Keep the fixed Chinese interface available even when installed on an English device.
    bundle { language { enableSplit = false } }
    defaultConfig {
        applicationId = "net.ankio.ledger"
        minSdk = 30
        targetSdk = 36
        // Fork 与官方共用同一套版本号格式，只有更新渠道不同。
        val versionNameValue = if (forkRelease) "0.5.125-v6" else "0.5.114-v6"
        versionCode = if (forkRelease) 132 else 120
        versionName = versionNameValue
        // 更新源随发行渠道固定，避免 fork 包误拉取官方签名的安装包。
        buildConfigField("String", "UPDATE_REPOSITORY", if (forkRelease) "\"zxbdzh/huayoupu-ledger\"" else "\"\"")
        // 关于页展示当前版本更新日志；与发布脚本读同一份发行说明，缺失时留空即可。
        buildConfigField("String", "RELEASE_NOTES", releaseNotesLiteral(versionNameValue))
        buildConfigField("String", "LOCAL_OCR_ENGINE", "\"paddle-v6-tiny\"")
        buildConfigField("String", "LOCAL_OCR_LABEL", "\"PaddleOCR V6 Tiny\"")
        testInstrumentationRunner = providers.gradleProperty("ledgerTestRunner").getOrElse("androidx.test.runner.AndroidJUnitRunner")
        ndk { abiFilters += ledgerAbi }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    kotlinOptions { jvmTarget = "21" }
    buildFeatures { buildConfig = true }
    // Every variant consumes one generated copy: no duplicate asset overlays and no source rewriting.
    sourceSets.getByName("main").assets.setSrcDirs(emptyList<String>())
    if (forkRelease) {
        // 只有 fork 发行渠道需要联网检查和调用系统安装器。
        listOf("debug", "release").forEach { sourceSets.getByName(it).manifest.srcFile("src/fork/AndroidManifest.xml") }
    }
    buildTypes {
        debug {
            // 调试包允许明文 HTTP，便于连接本机或局域网服务；发布包保持系统默认禁止。
            manifestPlaceholders["cleartextTraffic"] = "true"
        }
        release {
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            manifestPlaceholders["cleartextTraffic"] = "false"
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}

androidComponents {
    onVariants { variant ->
        val protected = variant.buildType == "release"
        val assetsTask = tasks.register<PrepareLedgerAssets>("prepare${variant.name.replaceFirstChar { it.uppercase() }}LedgerAssets") {
            sourceAssets.set(layout.projectDirectory.dir("src/main/assets"))
            protectionTools.set(webProtectionDirectory)
            protectionSources.from(webProtectionDirectory.file("prepare-assets.cjs"),
                rootProject.file("LICENSE"),
                webProtectionDirectory.file("package.json"), webProtectionDirectory.file("package-lock.json"),
                webProtectionDirectory.file("LICENSE.javascript-obfuscator.BSD"))
            protectJavaScript.set(protected)
            targetAbi.set(ledgerAbi)
            runtimeCoordinates.set(providers.provider {
                configurations.getByName("${variant.name}RuntimeClasspath").incoming.resolutionResult.allComponents
                    .mapNotNull { it.moduleVersion?.let { id -> "${id.group}:${id.name}:${id.version}" } }.distinct()
            })
            v6Inputs.from(rootProject.file("scripts/prepare-ledger-v6-assets.py"),
                rootProject.file("third_party/ocr-runtime/config/upstream-lock.json"), rootProject.file("third_party/ocr-runtime/config/ledger-v6-runtime-lock.json"),
                rootProject.fileTree("third_party/ocr-runtime/licenses"),
                rootProject.fileTree(".tools/ocr-ab/sdk/src/main"), rootProject.file(".tools/ocr-ab/sdk/LICENSE"),
                rootProject.file(".tools/ocr-ab/sdk/proguard-rules.pro"),
                rootProject.fileTree(".tools/ocr-ab/v6-assets"), rootProject.fileTree(".tools/ocr-native") { include("*-$ledgerAbi.aar") })
            outputDirectory.set(layout.buildDirectory.dir("generated/ledgerAssets/${variant.name}"))
            if (protected) dependsOn(installReleaseWebTools)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(assetsTask, PrepareLedgerAssets::outputDirectory)
    }
}
dependencies {
    implementation(project(":core"))
    implementation(project(":paddle-ocr-sdk"))
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    // Android 单元测试里的 org.json 是桩实现，视觉 AI 解析测试需要真实 JSON。
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
