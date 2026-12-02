package dev.tilbrook.gradle.verifier.task

import dev.tilbrook.gradle.verifier.LockProjector
import dev.tilbrook.gradle.verifier.VerifierLayout
import dev.tilbrook.gradle.verifier.VerifierOptions
import dev.tilbrook.gradle.verifier.model.ModuleCoordinates
import dev.tilbrook.gradle.verifier.model.ModuleLockfile
import dev.tilbrook.gradle.verifier.model.Projections
import dev.tilbrook.gradle.verifier.module.ModuleGenerator
import dev.tilbrook.gradle.verifier.parseModuleLockfile
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/** Writes `module.lockfile` of one module. */
@DisableCachingByDefault(because = "Describes what repositories currently serve")
abstract class GenerateModuleLockfile : DefaultTask() {
  @Transient
  @get:Internal
  internal var generator: ModuleGenerator? = null

  @TaskAction
  fun generate() {
    val generator = generator ?: throw GradleException(
      "$path must be requested on the command line, so that enforcement is off while lockfiles are generated",
    )
    generator.generate()
  }
}

/**
 * Configures Gradle's locking and verification from the module lockfile and compares the module with it.
 *
 * Gradle resolves configurations long before the first task runs, so the derived files are also
 * written when settings are evaluated. This task checks the result and fails with one readable report.
 */
@DisableCachingByDefault(because = "Validation must observe the actual state of the build")
abstract class ConfigureModuleLockValidation : DefaultTask() {
  @get:Internal abstract val modulePath: Property<String>

  @get:Internal abstract val verifierOptions: Property<VerifierOptions>

  @get:Internal abstract val verifierLayout: Property<VerifierLayout>

  @get:Internal abstract val lockfilePath: Property<String>

  @get:Internal abstract val lockfileText: Property<String>

  @get:Internal abstract val moduleType: Property<String>

  @get:Internal abstract val resolved: MapProperty<String, List<String>>

  @get:Internal abstract val artifacts: ConfigurableFileCollection

  @get:Internal abstract val artifactNames: SetProperty<String>

  @TaskAction
  fun validate() {
    val options = verifierOptions.get()
    val module = modulePath.get()
    val regenerate = "Run ./gradlew ${module.trimEnd(':')}:${VerifierOptions.GENERATE_TASK}"
    val actual = resolved.get()
    val text = lockfileText.orNull
    if (text == null) {
      if (actual.isEmpty()) return
      throw GradleException("Module '$module' has no ${ModuleLockfile.FILE_NAME}. $regenerate")
    }
    val lockfile = parseModuleLockfile(text, java.io.File(lockfilePath.get()), module)
    if (options.locking) LockProjector(options, verifierLayout.get()).projectLocking(module, lockfile)

    val problems = mutableListOf<String>()
    if (lockfile.type != moduleType.get()) {
      problems += "module type is '${moduleType.get()}' but '${lockfile.type}' was locked"
    }
    if (options.currentHost !in lockfile.hosts) {
      problems += "host ${options.currentHost} was not resolved, only ${lockfile.hosts.sorted().joinToString()}"
    }
    if (options.locking) compare(lockfile, actual, options, problems)
    if (options.verification) {
      val files = artifacts.files
      logger.info("Verified {} files of module '{}'", files.size, module)
      // Gradle verifies against the union of all modules, so a file that is missing here could be
      // vouched for by another module. Each module has to account for its own files.
      val listed = lockfile.components.flatMapTo(HashSet()) { component -> component.files.map { "${component.id} ${it.name}" } }
      (artifactNames.get() - listed).sorted().forEach { problems += "$it has no checksum" }
    }
    if (problems.isNotEmpty()) {
      throw GradleException(
        problems.joinToString("\n", "Module '$module' does not match its ${ModuleLockfile.FILE_NAME}:\n", "\n$regenerate") { "  - $it" },
      )
    }
  }

  private fun compare(
    lockfile: ModuleLockfile,
    actual: Map<String, List<String>>,
    options: VerifierOptions,
    problems: MutableList<String>,
  ) {
    (lockfile.configurations - actual.keys).sorted().forEach { problems += "configuration '$it' no longer exists" }
    val locked = lockfile.lockedOn(options.currentHost)
    actual.toSortedMap().forEach { (configuration, ids) ->
      val expected = locked[configuration]?.map(ModuleCoordinates::toString)
      if (expected == null) {
        problems += "configuration '$configuration' is not locked"
      } else {
        (ids - expected.toSet()).forEach { problems += "$configuration resolved $it, which is not locked" }
        (expected - ids.toSet()).forEach { problems += "$configuration did not resolve $it, which is locked" }
      }
    }
  }
}

/** Merges every module lockfile into one lockfile in Gradle's native format. */
@DisableCachingByDefault(because = "Merging text files is faster than the cache")
abstract class MergeModuleLockfiles : DefaultTask() {
  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val lockfiles: ConfigurableFileCollection

  @get:OutputFile
  abstract val mergedLockfile: RegularFileProperty

  @TaskAction
  fun merge() {
    val files = lockfiles.files.filter { it.isFile }
    if (files.isEmpty()) {
      throw GradleException("There is no ${ModuleLockfile.FILE_NAME} to merge. Run ./gradlew ${VerifierOptions.GENERATE_TASK}")
    }
    val parsed = files.map { ModuleLockfile.parse(it.readText(), it.path) }
    mergedLockfile.get().asFile.writeText(Projections.mergedLockfile(parsed))
    logger.lifecycle("Merged {} module lockfiles into {}", parsed.size, mergedLockfile.get().asFile)
  }
}
