package dev.tilbrook.gradle.verifier

import dev.tilbrook.gradle.verifier.internal.GradleVerification
import dev.tilbrook.gradle.verifier.internal.RepositoryRegistry
import dev.tilbrook.gradle.verifier.model.InvalidModuleLockfileException
import dev.tilbrook.gradle.verifier.model.ModuleLockfile
import dev.tilbrook.gradle.verifier.model.RepositoryPins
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
      val effective = try {
        when {
          options.generating -> options.also { GeneratorSession.start(settings, options, layout, modules, verification) }
          options.enforcing -> enforce(settings, options, layout, modules, verification)
          else -> options
        }
      } catch (e: InvalidModuleLockfileException) {
        throw GradleException("${e.message}\nRun ./gradlew ${VerifierOptions.GENERATE_TASK} to regenerate the lockfiles", e)
      }
      if (effective.watchesRepositories) {
        val registry = RepositoryRegistry.of(settings.gradle)
        registry.watch(settings.pluginManagement.repositories)
        registry.watch(settings.dependencyResolutionManagement.repositories)
      }
      settings.gradle.lifecycle.beforeProject(ModuleAction(ModuleSetup(effective, layout), modules))
    }
  }

  /** Returns the options the modules enforce, which are dormant in a build that has not generated any lockfile yet. */
  private fun enforce(
    settings: Settings,
    options: VerifierOptions,
    layout: VerifierLayout,
    modules: Map<String, File>,
    verification: GradleVerification,
  ): VerifierOptions {
    val lockfiles = modules.mapNotNull { (path, dir) ->
      val file = layout.moduleLockfile(dir)
      // Read through a provider to make the content an input of the configuration cache.
      val text = settings.providers.fileContents(settings.layout.rootDirectory.file(file.path)).asText.orNull
      text?.let { path to parseModuleLockfile(it, file, path) }
    }.toMap()

    val logger = Logging.getLogger(UnifiedDependencyVerifierPlugin::class.java)
    // Adding the plugin must not break the next build or IDE sync. Once any module has a lockfile, every module
    // needs one, so that adding a module or deleting one lockfile cannot switch enforcement off unnoticed.
    if (lockfiles.isEmpty()) {
      if (!options.requireLockfiles) {
        logger.lifecycle(
          "No ${ModuleLockfile.FILE_NAME} exists yet, so dependencies are neither locked nor verified. " +
            "Run ./gradlew ${VerifierOptions.GENERATE_TASK} build and commit the result to start enforcing them.",
        )
        return options.dormant()
      }
      logger.warn(
        "No ${ModuleLockfile.FILE_NAME} exists, and ${VerifierOptions.REQUIRE_LOCKFILES} is on (it is by default when " +
          "the CI environment variable is set), so every dependency will be rejected. " +
          "Run ./gradlew ${VerifierOptions.GENERATE_TASK} build and commit the result.",
      )
    }

    val projector = LockProjector(options, layout)
    if (options.locking) modules.keys.forEach { projector.projectLocking(it, lockfiles[it]) }
    // `--write-verification-metadata` is Gradle's own generator, leave it alone.
    val verify = options.verification && settings.startParameter.writeDependencyVerifications.isEmpty()
    if (options.verification) {
      listOf(layout.keyring, layout.projectGradleDir.resolve("verification-metadata.xml")).forEach {
        settings.providers.fileContents(settings.layout.rootDirectory.file(it.path)).asText.orNull
      }
      val ideSync = settings.providers.systemProperty("idea.sync.active").orNull.toBoolean()
      projector.projectVerification(lockfiles.values, ideSync)
    }
    val pins = if (options.repositories) RepositoryPins.of(lockfiles.values).takeUnless { it.isEmpty } else null
    if (verify || pins != null) {
      verification.enforce(
        gradleDir = layout.verificationDir.takeIf { verify },
        pins = pins,
        registry = RepositoryRegistry.of(settings.gradle),
        rootDir = layout.rootDir,
      )
    }
    return options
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
