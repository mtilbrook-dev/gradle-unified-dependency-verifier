package dev.tilbrook.gradle.verifier

import dev.tilbrook.gradle.verifier.internal.GradleVerification
import dev.tilbrook.gradle.verifier.model.InvalidModuleLockfileException
import dev.tilbrook.gradle.verifier.model.ModuleLockfile
import dev.tilbrook.gradle.verifier.module.ModuleLockBasePlugin
import dev.tilbrook.gradle.verifier.task.MergeModuleLockfiles
import org.gradle.api.GradleException
import org.gradle.api.IsolatedAction
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.initialization.ProjectDescriptor
import org.gradle.api.initialization.Settings
import org.gradle.api.internal.GradleInternal
import org.gradle.api.logging.Logging
import java.io.File
import java.io.Serializable

/** What the settings plugin hands to every project. */
open class ModuleSetup(
  internal val options: VerifierOptions,
  internal val layout: VerifierLayout,
) : Serializable

class UnifiedDependencyVerifierPlugin : Plugin<Settings> {

  override fun apply(settings: Settings) {
    val options = VerifierOptions.from(settings.providers, settings.startParameter.taskNames)
    val layout = VerifierLayout(
      rootDir = settings.rootDir,
      cacheDir = settings.startParameter.projectCacheDir ?: settings.rootDir.resolve(".gradle"),
    )
    // Projects are only known once the settings script has run, and nothing has resolved project
    // dependencies before that.
    settings.gradle.settingsEvaluated {
      val modules = modules(settings.rootProject)
      val verification = GradleVerification(settings.gradle as GradleInternal)
      try {
        when {
          options.generating -> GeneratorSession.start(settings, options, layout, modules, verification)
          options.enforcing -> enforce(settings, options, layout, modules, verification)
        }
      } catch (e: InvalidModuleLockfileException) {
        throw GradleException("${e.message}\nRun ./gradlew ${VerifierOptions.GENERATE_TASK} to regenerate the lockfiles", e)
      }
      settings.gradle.lifecycle.beforeProject(ModuleAction(ModuleSetup(options, layout), modules))
    }
  }

  private fun enforce(
    settings: Settings,
    options: VerifierOptions,
    layout: VerifierLayout,
    modules: Map<String, File>,
    verification: GradleVerification,
  ) {
    val lockfiles = modules.mapNotNull { (path, dir) ->
      val file = layout.moduleLockfile(dir)
      // Read through a provider to make the content an input of the configuration cache.
      val text = settings.providers.fileContents(settings.layout.rootDirectory.file(file.path)).asText.orNull
      text?.let { path to parseModuleLockfile(it, file, path) }
    }.toMap()

    val projector = LockProjector(options, layout)
    if (options.locking) modules.keys.forEach { projector.projectLocking(it, lockfiles[it]) }
    if (options.verification) {
      if (lockfiles.isEmpty()) {
        Logging.getLogger(UnifiedDependencyVerifierPlugin::class.java).warn(
          "No ${ModuleLockfile.FILE_NAME} found. Dependency verification will reject every dependency until you run " +
            "./gradlew ${VerifierOptions.GENERATE_TASK}",
        )
      }
      listOf(layout.keyring, layout.projectGradleDir.resolve("verification-metadata.xml")).forEach {
        settings.providers.fileContents(settings.layout.rootDirectory.file(it.path)).asText.orNull
      }
      val ideSync = settings.providers.systemProperty("idea.sync.active").orNull.toBoolean()
      projector.projectVerification(lockfiles.values, ideSync)
      // `--write-verification-metadata` is Gradle's own generator, leave it alone.
      if (settings.startParameter.writeDependencyVerifications.isEmpty()) verification.enforce(layout.verificationDir)
    }
  }

  private fun modules(project: ProjectDescriptor): Map<String, File> =
    mapOf(project.path to project.projectDir) + project.children.map(::modules).fold(emptyMap()) { a, b -> a + b }
}

/** Runs for every project before its build script and must not share state between projects. */
internal class ModuleAction(private val setup: ModuleSetup, private val modules: Map<String, File>) : IsolatedAction<Project> {
  override fun execute(project: Project) {
    project.extensions.add(ModuleSetup::class.java, "unifiedDependencyVerifierSetup", setup)
    project.pluginManager.apply(ModuleLockBasePlugin::class.java)
    if (project.path == ":") {
      val lockfiles = modules.values.map(setup.layout::moduleLockfile)
      val generateTasks = modules.keys.map { "${it.trimEnd(':')}:${VerifierOptions.GENERATE_TASK}" }
      project.tasks.register(VerifierOptions.MERGE_TASK, MergeModuleLockfiles::class.java) {
        group = ModuleLockBasePlugin.TASK_GROUP
        description = "Merges every ${ModuleLockfile.FILE_NAME} into gradle.lockfile at the project root"
        this.lockfiles.from(lockfiles)
        if (setup.options.generating) mustRunAfter(generateTasks)
        mergedLockfile.set(project.layout.projectDirectory.file("gradle.lockfile"))
      }
    }
  }
}
