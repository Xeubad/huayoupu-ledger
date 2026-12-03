import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import javax.inject.Inject

/**
 * 生成打包资产。Gradle 9 不再允许实例化构建脚本内定义的任务类（会报 non-static inner class），
 * 因此迁到 buildSrc；启动外部进程改用注入的 ExecOperations。
 */
abstract class PrepareLedgerAssets : DefaultTask() {
    @get:Inject abstract val execOperations: ExecOperations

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
        execOperations.exec {
            commandLine(
                "node", protectionTools.file("prepare-assets.cjs").get().asFile.absolutePath,
                sourceAssets.get().asFile.absolutePath, outputDirectory.get().asFile.absolutePath,
                if (protectJavaScript.get()) "release" else "debug"
            )
        }
        val coordinates = temporaryDir.resolve("coordinates.txt")
        coordinates.writeText(runtimeCoordinates.get().joinToString("\n"))
        execOperations.exec {
            commandLine(
                project.providers.gradleProperty("ledgerPython").getOrElse("python"),
                project.rootProject.file("scripts/prepare-ledger-v6-assets.py"),
                "--output", outputDirectory.get().asFile, "--abi", targetAbi.get(),
                "--coordinates", coordinates
            )
        }
    }
}
