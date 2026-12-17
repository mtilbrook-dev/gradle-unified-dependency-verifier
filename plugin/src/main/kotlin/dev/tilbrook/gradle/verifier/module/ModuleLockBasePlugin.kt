package dev.tilbrook.gradle.verifier.module

import dev.tilbrook.gradle.verifier.GeneratorSession
import dev.tilbrook.gradle.verifier.ModuleSetup
import dev.tilbrook.gradle.verifier.VerifierOptions
import dev.tilbrook.gradle.verifier.internal.RepositoryRegistry
import dev.tilbrook.gradle.verifier.model.ModuleLockfile
import dev.tilbrook.gradle.verifier.parseModuleLockfile
import dev.tilbrook.gradle.verifier.task.ConfigureModuleLockValidation
import dev.tilbrook.gradle.verifier.task.GenerateModuleLockfile
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.ArtifactCollection
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.internal.component.external.model.ModuleComponentArtifactIdentifier
import org.gradle.language.base.plugins.LifecycleBasePlugin

/** Applied to every project. Registers the tasks and connects Gradle's locking to the derived lock state. */
class ModuleLockBasePlugin : Plugin<Project> {
  private val types = sortedSetOf<ModuleType>()
  private val tooling = mutableListOf<() -> List<String>>()
  private lateinit var project: Project
  private lateinit var setup: ModuleSetup
  private val handled = mutableSetOf<String>()

  internal fun addType(type: ModuleType) {
    if (!types.add(type)) return
    if (setup.options.enforcing && setup.options.locking) {
      project.configurations.configureEach {
        if (isLocked(name) && handled.add(name)) lock(this)
      }
    }
  }

  internal fun addTooling(coordinates: () -> List<String>) {
    tooling += coordinates
  }

  internal fun isLocked(configuration: String): Boolean =
    types.any { it.isClasspath(configuration) } && !setup.options.isIgnored(configuration)

  internal val typeId: String get() = types.firstOrNull()?.id ?: ModuleType.NONE

  override fun apply(project: Project) {
    this.project = project
    setup = project.extensions.findByType(ModuleSetup::class.java) ?: throw GradleException(
      "Apply the settings plugin 'dev.tilbrook.unified-dependency-verifier' instead of applying module plugins directly",
    )
    ModuleType.values().forEach { type ->
      type.triggers.forEach { id ->
        project.pluginManager.withPlugin(id) { project.pluginManager.apply(pluginOf(type)) }
      }
    }
    if (setup.options.enforcing && setup.options.locking) {
      project.dependencyLocking.lockFile.set(setup.layout.gradleLockfile(project.path))
    }
    if (setup.options.watchesRepositories) {
      val registry = RepositoryRegistry.of(project.gradle)
      registry.watch(project.repositories)
      registry.watch(project.buildscript.repositories)
    }
    registerGenerate()
    registerValidate()
  }

  private fun pluginOf(type: ModuleType) = when (type) {
    ModuleType.KOTLIN_MULTIPLATFORM -> KotlinMultiplatformModulePlugin::class.java
    ModuleType.ANDROID -> AndroidModulePlugin::class.java
    ModuleType.KOTLIN_JVM -> KotlinJvmModulePlugin::class.java
    ModuleType.JAVA -> JavaModulePlugin::class.java
  }

  private fun lock(configuration: Configuration) {
    configuration.resolutionStrategy.activateDependencyLocking()
    // Gradle treats a configuration without lock state as unlocked. A classpath that is missing from
    // the module lockfile must fail instead, otherwise adding one would bypass enforcement.
    val name = configuration.name
    val path = project.path
    val known = knownConfigurations
    configuration.incoming.beforeResolve {
      if (name !in known.value.orEmpty()) {
        val reason = if (known.value == null) "there is no ${ModuleLockfile.FILE_NAME}" else "it is not in ${ModuleLockfile.FILE_NAME}"
        throw GradleException(
          "Configuration '$name' of module '$path' is not locked because $reason. " +
            "Run ./gradlew ${path.trimEnd(':')}:${VerifierOptions.GENERATE_TASK}",
        )
      }
    }
  }

  private val knownConfigurations: Lazy<Set<String>?> = lazy {
    val file = setup.layout.moduleLockfile(project.projectDir)
    project.providers.fileContents(project.layout.projectDirectory.file(file.path)).asText.orNull
      ?.let { parseModuleLockfile(it, file, project.path).configurations }
  }

  private fun lockedConfigurations(): List<Configuration> =
    project.configurations.filter { isLocked(it.name) && it.isUsable() }.sortedBy { it.name }

  private fun registerGenerate() {
    val session = if (setup.options.generating) GeneratorSession.of(project.gradle) else null
    project.tasks.register(VerifierOptions.GENERATE_TASK, GenerateModuleLockfile::class.java) {
      group = TASK_GROUP
      description = "Resolves every configuration of this module and writes its ${ModuleLockfile.FILE_NAME}"
      notCompatibleWithConfigurationCache("records everything that Gradle resolves in this build")
      outputs.upToDateWhen { false }
      generator = session?.let { ModuleGenerator(project, this@ModuleLockBasePlugin, setup, it) }
    }
  }

  internal fun toolingCoordinates(): List<String> = tooling.flatMap { it() }

  private fun registerValidate() {
    val options = setup.options
    val layout = setup.layout
    val path = project.path
    val validate = project.tasks.register(VerifierOptions.VALIDATE_TASK, ConfigureModuleLockValidation::class.java) {
      group = TASK_GROUP
      description = "Configures locking and verification from ${ModuleLockfile.FILE_NAME} and checks this module against it"
      modulePath.set(path)
      verifierOptions.set(options)
      verifierLayout.set(layout)
      onlyIf("validation is enabled") { options.enforcing }
      lockfilePath.set(layout.moduleLockfile(project.projectDir).path)
      lockfileText.set(project.providers.fileContents(project.layout.projectDirectory.file(ModuleLockfile.FILE_NAME)).asText)
      if (options.enforcing) {
        moduleType.set(project.provider { typeId })
        resolved.set(project.provider { lockedConfigurations().associate { it.name to resolvedIds(it) } })
        artifacts.from(project.provider { lockedConfigurations().map { externalArtifacts(it).artifactFiles } })
        artifactNames.set(project.provider { lockedConfigurations().flatMapTo(sortedSetOf(), ::artifactNames) })
      }
    }
    project.pluginManager.withPlugin("lifecycle-base") {
      project.tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) { dependsOn(validate) }
    }
  }

  private fun resolvedIds(configuration: Configuration): List<String> =
    configuration.incoming.resolutionResult.allComponents
      .map(ResolvedComponentResult::getId)
      .filterIsInstance<ModuleComponentIdentifier>()
      .map { "${it.group}:${it.module}:${it.version}" }
      .distinct()
      .sorted()

  /** Reading these files is what makes Gradle compare checksums and signatures. */
  private fun externalArtifacts(configuration: Configuration): ArtifactCollection =
    configuration.incoming.artifactView { componentFilter { it is ModuleComponentIdentifier } }.artifacts

  /** Snapshots are left out because Gradle does not verify them. */
  private fun artifactNames(configuration: Configuration): List<String> =
    externalArtifacts(configuration).artifacts.mapNotNull { it.id as? ModuleComponentArtifactIdentifier }
      .filterNot { it.componentIdentifier.version.endsWith("-SNAPSHOT") }
      .map { "${it.componentIdentifier.displayName} ${it.fileName}" }

  companion object {
    const val TASK_GROUP = "dependency verification"
  }
}

internal fun Configuration.isUsable(): Boolean =
  isCanBeResolved &&
    (this as? org.gradle.api.internal.artifacts.configurations.ConfigurationInternal)?.isDeprecatedForResolution != true
