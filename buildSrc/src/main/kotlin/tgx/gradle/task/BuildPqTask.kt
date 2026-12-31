package tgx.gradle.task

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import javax.inject.Inject

/** Збирає PQ-OMEMO2 (Rust) для вказаних архітектур; «host» означає сам комп'ютер, для модульних тестів. */
@DisableCachingByDefault(because = "cargo keeps its own cache")
abstract class BuildPqTask : DefaultTask() {
  @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: ConfigurableFileCollection
  @get:Internal abstract val directory: DirectoryProperty
  @get:Input abstract val abis: ListProperty<String>
  @get:Internal abstract val sdkDir: Property<String>
  /** Проміжні файли cargo; CARGO_TARGET_DIR має перевагу. */
  @get:Internal abstract val targetDir: DirectoryProperty
  @get:OutputDirectory abstract val outputDir: DirectoryProperty
  @get:Inject abstract val exec: ExecOperations

  @TaskAction fun build() {
    exec.exec {
      commandLine(listOf("bash", directory.file("build.sh").get().asFile.path, outputDir.get().asFile.path) + abis.get())
      environment("ANDROID_SDK_ROOT", sdkDir.get())
      environment("CARGO_TARGET_DIR", System.getenv("CARGO_TARGET_DIR") ?: targetDir.get().asFile.path)
    }
  }
}
