import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.PathSensitivity

plugins { id("com.android.application"); kotlin("android") }

// 官方版号可以不带后缀；自定义版号必须是 xeu-V数字.数字.数字。
val officialVersion = "0.5.114"
val xeuVersion = "xeu-V1.0.1"
require(Regex("""xeu-V\d+\.\d+\.\d+""").matches(xeuVersion)) { "自定义版号格式无效：$xeuVersion" }
val appVersion = "$officialVersion-$xeuVersion"

// versionCode 必须随每次发版单调递增，否则线上永远收不到更新，而且不会有任何报错。
// 这里从两个版号推导：官方 patch 每 +1 记一万，自定义号占末三位（V1.2.3 → 123），
// 不用手工改数字，也就不会忘。114 → 1140000，下一个官方补丁 115 → 1150000。
val versionCodeValue = run {
    val official = officialVersion.split('.').mapNotNull(String::toIntOrNull)
    val custom = xeuVersion.removePrefix("xeu-V").split('.').mapNotNull(String::toIntOrNull)
    require(official.size == 3 && custom.size == 3) { "版号必须是三段数字：$appVersion" }
    require(official[1] in 0..999 && official[2] in 0..999) { "官方版号超出 versionCode 推导范围：$officialVersion" }
    require(custom.all { it in 0..9 }) { "自定义版号每段只能是一位数字：$xeuVersion" }
    official[1] * 1_000_000 + official[2] * 1_000 + custom[0] * 100 + custom[1] * 10 + custom[2]
}

// 联网检查更新默认关闭：花有谱的定位是"不联网也能记账"，所以默认清单不带 INTERNET。
// 需要应用内检查更新时用 -PledgerOnlineUpdate=true 构建，会换成带 INTERNET 的清单，
// 并在 BuildConfig.ONLINE_UPDATE 里打开对应的界面入口。
val onlineUpdate = providers.gradleProperty("ledgerOnlineUpdate").getOrElse("false").toBoolean()
val updateFeed = providers.gradleProperty("ledgerUpdateFeed")
    .getOrElse("https://github.com/Xeubad/huayoupu-ledger/releases/latest/download/update.json")
require(updateFeed.startsWith("https://")) { "更新地址必须是 https：$updateFeed" }
// 可选镜像：逗号分隔的完整 URL，主地址失败时按顺序尝试。默认留空，
// 发布时不带任何第三方地址；需要时用 -PledgerUpdateMirrors=https://…,https://… 传入。
val updateMirrors = providers.gradleProperty("ledgerUpdateMirrors").getOrElse("")

val ledgerAbi = providers.gradleProperty("ledgerAbi").getOrElse("arm64-v8a")
require(ledgerAbi in listOf("arm64-v8a", "x86_64")) { "Unsupported ledger ABI" }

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
abstract class PrepareReleaseNotes : DefaultTask() {
    @get:InputFile abstract val notes: RegularFileProperty
    @get:Input abstract val expectedVersion: Property<String>
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @TaskAction fun prepare() {
        val text = notes.get().asFile.readText()
        val heading = text.lineSequence().firstOrNull { it.matches(Regex("""#{1,3}\s+.*""")) }
            ?: error(".github/RELEASE_NOTES.md 缺少版本标题")
        require(heading.contains(expectedVersion.get())) {
            "发布说明标题 ${expectedVersion.get()} 与应用版本不一致：$heading"
        }
        val version = expectedVersion.get()
        if (version.contains('-')) {
            val suffix = version.substringAfter('-')
            require(Regex("""xeu-V\d+\.\d+\.\d+""").matches(suffix)) { "自定义版号格式无效：$suffix" }
        }
        outputDirectory.get().asFile.apply {
            mkdirs()
            resolve("release-notes.md").writeText(text)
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
        versionCode = versionCodeValue
        versionName = appVersion
        buildConfigField("String", "LOCAL_OCR_ENGINE", "\"paddle-v6-tiny\"")
        buildConfigField("String", "LOCAL_OCR_LABEL", "\"PaddleOCR V6 Tiny\"")
        buildConfigField("boolean", "ONLINE_UPDATE", onlineUpdate.toString())
        buildConfigField("String", "UPDATE_FEED", "\"$updateFeed\"")
        buildConfigField("String", "UPDATE_MIRRORS", "\"$updateMirrors\"")
        buildConfigField("String", "UPDATE_PAGE", "\"https://github.com/Xeubad/huayoupu-ledger/releases\"")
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
    // 两份清单只差一层权限；默认产物保持"无网络"，联网更新需要显式打开构建开关。
    sourceSets.getByName("main").manifest.srcFile(
        if (onlineUpdate) "src/main/AndroidManifest-online.xml" else "src/main/AndroidManifest.xml")
    buildTypes {
        release {
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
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
        val notesTask = tasks.register<PrepareReleaseNotes>("prepare${variant.name.replaceFirstChar { it.uppercase() }}ReleaseNotes") {
            notes.set(rootProject.file(".github/RELEASE_NOTES.md"))
            expectedVersion.set(appVersion)
            outputDirectory.set(layout.buildDirectory.dir("generated/releaseNotes/${variant.name}"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(notesTask, PrepareReleaseNotes::outputDirectory)
    }
}
dependencies {
    implementation(project(":core"))
    implementation(project(":paddle-ocr-sdk"))
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
