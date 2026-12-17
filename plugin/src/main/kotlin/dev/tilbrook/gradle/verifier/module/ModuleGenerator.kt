package dev.tilbrook.gradle.verifier.module

import dev.tilbrook.gradle.verifier.GeneratorSession
import dev.tilbrook.gradle.verifier.ModuleSetup
import dev.tilbrook.gradle.verifier.VerifierOptions
import dev.tilbrook.gradle.verifier.host.Host
import dev.tilbrook.gradle.verifier.host.HostName
import dev.tilbrook.gradle.verifier.internal.ArtifactRecorder
import dev.tilbrook.gradle.verifier.internal.RepositoryRegistry
import dev.tilbrook.gradle.verifier.internal.coordinates
import dev.tilbrook.gradle.verifier.model.ConfigurationUse
import dev.tilbrook.gradle.verifier.model.LockedComponent
import dev.tilbrook.gradle.verifier.model.ModuleCoordinates
import dev.tilbrook.gradle.verifier.model.ModuleLockfile
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.ArtifactView
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ConfigurationContainer
import org.gradle.api.artifacts.ModuleDependency
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.dsl.DependencyHandler
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.Named
import org.gradle.api.artifacts.repositories.ArtifactRepository
import org.gradle.api.initialization.resolve.RepositoriesMode
import org.gradle.api.internal.GradleInternal
import org.gradle.api.internal.artifacts.result.ResolvedComponentResultInternal
import org.gradle.internal.component.external.model.ModuleComponentArtifactIdentifier
import org.gradle.maven.MavenModule
import org.gradle.maven.MavenPomArtifact
import org.gradle.nativeplatform.MachineArchitecture
import java.io.File

/**
 * Resolves everything one module resolves and turns it into a lockfile.
 *
 * It runs as a task action, after all build logic had its say, and looks only at resolution results.
 * Substitutions, constraints, platforms and conflict resolution are therefore already applied.
 */
internal class ModuleGenerator(
  private val project: Project,
  private val plugin: ModuleLockBasePlugin,
  private val setup: ModuleSetup,
  private val session: GeneratorSession,
) {
  private val options: VerifierOptions = setup.options
  private val recorder: ArtifactRecorder = session.recorder
  private val uses = sortedMapOf<ModuleCoordinates, Uses>()
  private val files = LinkedHashSet<ArtifactRecorder.FileKey>()
  /** The repositories that served each component to this module, as keys of the lockfile. */
  private val repositoryKeys = HashMap<ModuleCoordinates, MutableSet<String>>()
  private val registry = RepositoryRegistry.of(project.gradle)
  private val problems = mutableListOf<String>()

  /** Where artifacts and POMs can be looked up again, one for the module and one for its plugins. */
  private inner class Scope(
    val configurations: ConfigurationContainer,
    val dependencies: DependencyHandler,
    /** The repositories it resolves with. */
    val repositories: () -> List<ArtifactRepository>,
  ) {
    val components = sortedSetOf<ModuleCoordinates>()
    val losers = sortedSetOf<ModuleCoordinates>()
    val probed = HashMap<Pair<ModuleCoordinates, Host>, String?>()
    private val keys = HashMap<String, String?>()

    /**
     * The key of the repository resolution results call [name]. Names are only unique within one repository handler,
     * so the scope's own handler is asked first. Repositories a plugin added and removed again are found elsewhere.
     */
    fun keyOf(name: String): String? = keys.getOrPut(name) {
      val own = repositories().mapNotNull(RepositoryRegistry::descriptorOf).firstOrNull { it.name == name }
      if (own != null) RepositoryRegistry.keyOf(own, setup.layout.rootDir) else registry.keyOfName(name, setup.layout.rootDir)
    }
  }

  private class Uses {
    val direct = HashMap<String, MutableSet<Host>>()
    val transitive = HashMap<String, MutableSet<Host>>()
    val tooling = sortedSetOf<String>()
  }

  fun generate() {
    val module = Scope(project.configurations, project.dependencies, ::moduleRepositories)
    val lockedNames = sortedSetOf<String>()
    // Copy first, resolving one configuration can create others.
    project.configurations.toList().filter { it.isUsable() }.sortedBy { it.name }.forEach { configuration ->
      val locked = plugin.isLocked(configuration.name)
      if (locked) lockedNames += configuration.name
      resolve(module, configuration, locked)
    }
    plugin.toolingCoordinates().forEach { notation ->
      val detached = detached(module, listOf(notation))
      resolve(module, detached, locked = false, label = notation.split(':')[1])
    }
    files += recorder.resolveSiblings(files, options.hosts)
    resolveMetadata(module)

    val buildscript = Scope(project.buildscript.configurations, project.buildscript.dependencies) {
      project.buildscript.repositories.toList()
    }
    project.buildscript.configurations.findByName("classpath")?.let {
      resolve(buildscript, it, locked = false, label = "buildscript")
      resolveMetadata(buildscript)
    }

    if (problems.isNotEmpty()) {
      throw GradleException(
        problems.distinct().joinToString("\n", "Module '${project.path}' cannot be locked:\n") { "  - $it" } +
          "\nConfigurations that are broken on purpose can be skipped with ${VerifierOptions.IGNORED_CONFIGURATIONS}",
      )
    }
    val components = components()
    val target = setup.layout.moduleLockfile(project.projectDir)
    if (components.isEmpty() && lockedNames.isEmpty() && project.path != ":") {
      // A directory that only groups other modules.
      target.delete()
      return
    }
    val lockfile = ModuleLockfile(
      module = project.path,
      type = plugin.typeId,
      hosts = options.hosts.toSet(),
      configurations = lockedNames,
      components = components,
    )
    session.write(project.path, project.projectDir, lockfile)
  }

  private fun components(): List<LockedComponent> {
    val locked = recorder.lock(files)
    fun hosts(map: Map<String, Set<Host>>) = map.map { (name, hosts) ->
      ConfigurationUse(name, hosts.takeIf { it.size < options.hosts.size })
    }.toSet()
    return (uses.keys + files.map { it.component }).toSortedSet().map { id ->
      val use = uses[id]
      LockedComponent(
        id = id,
        direct = use?.direct?.let(::hosts).orEmpty(),
        transitive = use?.transitive?.let(::hosts).orEmpty(),
        tooling = when {
          use == null -> setOf(ModuleLockfile.METADATA)
          else -> use.tooling
        },
        // Parents and BOMs that cannot be resolved on their own fall back to where the build found them.
        repositories = repositoryKeys[id]?.toSortedSet() ?: recorder.repositoriesOf(id),
        files = locked.filterKeys { it.component == id }.values.toList(),
      )
    }.filter { it.files.isNotEmpty() || it.locked.isNotEmpty() }
  }

  private fun resolve(scope: Scope, configuration: Configuration, locked: Boolean, label: String = configuration.name) {
    val result = try {
      configuration.incoming.resolutionResult.root
    } catch (e: Exception) {
      if (locked) problems += "${configuration.name}: ${rootMessage(e)}"
      else project.logger.info("Not recording '{}' of '{}': {}", label, project.path, rootMessage(e))
      return
    }
    val components = record(scope, configuration, label, locked, result, required = locked)
    val variations = hostVariations(scope, configuration, components)
    val others = options.hosts.filter { it != options.currentHost }
    if (variations == null) {
      use(result, label, locked, options.hosts)
    } else {
      use(result, label, locked, listOf(options.currentHost).filter { it in options.hosts })
      others.forEach { host -> replay(scope, configuration, label, locked, host, variations) }
    }
  }

  private fun use(root: ResolvedComponentResult, label: String, locked: Boolean, hosts: List<Host>) {
    val components = walk(root)
    // A module can depend on itself, as tests of Android modules do. In the graph of a configuration it is
    // then the root, in a graph replayed for another host it is not.
    val declared = components.filter { it == root || isThisModule(it) }
      .flatMap { it.dependencies }.filterIsInstance<ResolvedDependencyResult>()
      .filterNot { it.isConstraint }.map { it.selected.id }.toSet()
    components.forEach { component ->
      val id = component.id as? ModuleComponentIdentifier ?: return@forEach
      val use = uses.getOrPut(id.coordinates(), ::Uses)
      when {
        !locked -> use.tooling += label
        component.id in declared -> use.direct.getOrPut(label, ::sortedSetOf) += hosts
        else -> use.transitive.getOrPut(label, ::sortedSetOf) += hosts
      }
    }
  }

  private fun isThisModule(component: ResolvedComponentResult): Boolean =
    (component.id as? ProjectComponentIdentifier)?.buildTreePath == project.buildTreePath

  /** Resolves the files of a graph and remembers which of them belong to this module. */
  private fun record(
    scope: Scope,
    configuration: Configuration,
    label: String,
    locked: Boolean,
    root: ResolvedComponentResult,
    required: Boolean,
  ): List<ModuleCoordinates> {
    val components = walk(root)
    noteRepositories(scope, components)
    components.flatMap { it.dependencies }.forEach { dependency ->
      if (dependency is UnresolvedDependencyResult && required) problems += "$label: ${rootMessage(dependency.failure)}"
      if (dependency is ResolvedDependencyResult) loser(dependency)?.let { scope.losers += it }
    }
    val external = components.mapNotNull { (it.id as? ModuleComponentIdentifier)?.coordinates() }
    scope.components += external
    external.forEach { files += recorder.metadataKeys(it) }

    val artifacts = configuration.incoming.artifactView(externalFiles).artifacts
    try {
      artifacts.artifacts.forEach { addFile(it) }
      if (required) artifacts.failures.forEach { problems += "$label: ${rootMessage(it)}" }
    } catch (e: Exception) {
      if (required) problems += "$label: ${rootMessage(e)}"
      else project.logger.info("No files for '{}' of '{}': {}", label, project.path, rootMessage(e))
    }
    return external
  }

  /**
   * The version that was asked for, if conflict resolution picked another one. Gradle reads, and
   * therefore verifies, its metadata on the way. Substituted modules are never read.
   */
  private fun loser(dependency: ResolvedDependencyResult): ModuleCoordinates? {
    val requested = dependency.requested as? ModuleComponentSelector ?: return null
    val selected = dependency.selected.id as? ModuleComponentIdentifier ?: return null
    return ModuleCoordinates(requested.group, requested.module, requested.version).takeIf {
      !dependency.isConstraint && it.group == selected.group && it.name == selected.module &&
        it.version != selected.version && it.version.isNotEmpty() && !DYNAMIC_VERSION.containsMatchIn(it.version)
    }
  }

  private fun addFile(artifact: ResolvedArtifactResult) {
    artifact.file
    when (val id = artifact.id) {
      is ModuleComponentArtifactIdentifier -> files += ArtifactRecorder.keyOf(id)
      else -> {
        // The output of an artifact transform, whose input is some file of the same component.
        val component = id.componentIdentifier as? ModuleComponentIdentifier ?: return
        files += recorder.keysOf(component.coordinates())
      }
    }
  }

  // region Hosts

  /** How a configuration differs between hosts. */
  private class Variations(val attributes: Boolean, val modules: Map<ModuleCoordinates, HostName>)

  private fun hostVariations(scope: Scope, configuration: Configuration, components: List<ModuleCoordinates>): Variations? {
    val attributes = configuration.attributes.keySet().any { it.name == OS_ATTRIBUTE || it.name == ARCH_ATTRIBUTE }
    val named = components.mapNotNull { id -> HostName.parse(id.name)?.let { id to it } }
    val modules = named.groupBy { (id, name) -> id.group to name.family }.values
      // A graph with several hosts of one family lists them explicitly and looks the same everywhere.
      .mapNotNull { it.singleOrNull() }
      .filter { (_, name) -> name.runsOn(options.currentHost) }
      .filter { (id, name) -> options.hosts.any { !name.runsOn(it) && counterpart(scope, id, name, it) != null } }
      .toMap()
    return if (attributes || modules.isNotEmpty()) Variations(attributes, modules) else null
  }

  /** The name under which [id] is published for [host], if it is. */
  private fun counterpart(scope: Scope, id: ModuleCoordinates, name: HostName, host: Host): String? =
    scope.probed.getOrPut(id to host) {
      if (name.runsOn(host)) return@getOrPut id.name
      name.candidatesFor(host).firstOrNull { candidate ->
        val detached = detached(scope, listOf("${id.group}:$candidate:${id.version}"), transitive = false)
        detached.incoming.resolutionResult.root.dependencies.all { it is ResolvedDependencyResult }
      }
    }

  /** Resolves a copy of the configuration the way it would resolve on [host]. */
  private fun replay(scope: Scope, configuration: Configuration, label: String, locked: Boolean, host: Host, variations: Variations) {
    val copy = configuration.copyRecursive()
    copy.resolutionStrategy.deactivateDependencyLocking()
    if (variations.attributes) {
      configuration.attributes.keySet().forEach { attribute ->
        when (attribute.name) {
          OS_ATTRIBUTE -> copy.setAttribute(attribute, host.os.id)
          ARCH_ATTRIBUTE -> copy.setAttribute(attribute, if (host.arch.id == "x86_64") MachineArchitecture.X86_64 else MachineArchitecture.ARM64)
        }
      }
    }
    val targets = HashMap<Pair<String, String>, String>()
    variations.modules.forEach { (id, name) ->
      val target = counterpart(scope, id, name, host)
      if (target != null) targets[id.group to id.name] = target
      else copy.exclude(mapOf("group" to id.group, "module" to id.name))
    }
    copy.resolutionStrategy.eachDependency {
      targets[requested.group to requested.name]?.let { useTarget("${requested.group}:$it:${target.version}") }
    }
    val root = copy.incoming.resolutionResult.root
    val unresolved = walk(root).flatMap { it.dependencies }.filterIsInstance<UnresolvedDependencyResult>()
    if (unresolved.isNotEmpty()) {
      project.logger.warn(
        "'{}' of '{}' cannot be fully resolved for {}: {}", label, project.path, host,
        unresolved.joinToString { it.attempted.displayName },
      )
    }
    record(scope, copy, label, locked, root, required = false)
    use(root, label, locked, listOf(host))
  }

  private fun Configuration.setAttribute(attribute: Attribute<*>, value: String) {
    @Suppress("UNCHECKED_CAST")
    when {
      attribute.type == String::class.java -> attributes.attribute(attribute as Attribute<String>, value)
      Named::class.java.isAssignableFrom(attribute.type) ->
        attributes.attribute(attribute as Attribute<Named>, project.objects.named(attribute.type as Class<Named>, value))
    }
  }

  // endregion

  private fun resolveMetadata(scope: Scope) {
    // Whether Gradle came across these in this build depends on caches and on what other modules did,
    // so they are read on purpose to always produce the same lockfile.
    scope.losers.forEach {
      noteRepositories(scope, walk(detached(scope, listOf(it.toString()), transitive = false).incoming.resolutionResult.root))
    }
    val closure = PomWalker { ids -> fetchPoms(scope, ids) }.closure(scope.components + scope.losers)
    closure.forEach { files += recorder.metadataKeys(it) }
    resolveRepositories(scope, closure.filter { it !in repositoryKeys })
  }

  /**
   * Parents and imported BOMs are read through artifact queries, whose results do not say which repository answered.
   * Resolving them as dependencies does. Each round holds one version of every module, so that none conflict.
   */
  private fun resolveRepositories(scope: Scope, ids: Collection<ModuleCoordinates>) {
    val rounds = ids.groupBy { it.group to it.name }.values
    (0 until (rounds.maxOfOrNull { it.size } ?: 0)).forEach { round ->
      val notations = rounds.mapNotNull { it.getOrNull(round)?.toString() }
      try {
        noteRepositories(scope, walk(detached(scope, notations, transitive = false).incoming.resolutionResult.root))
      } catch (e: Exception) {
        project.logger.info("Cannot tell where the metadata of '{}' came from: {}", project.path, rootMessage(e))
      }
    }
  }

  /** Resolution results name the repository of each component. Despite its name, `getRepositoryId` does the same. */
  private fun noteRepositories(scope: Scope, components: Collection<ResolvedComponentResult>) {
    components.forEach { component ->
      val id = component.id as? ModuleComponentIdentifier ?: return@forEach
      val name = (component as? ResolvedComponentResultInternal)?.repositoryName ?: return@forEach
      scope.keyOf(name)?.let { repositoryKeys.getOrPut(id.coordinates(), ::sortedSetOf) += it }
    }
  }

  /** What the module's own configurations resolve with, as Gradle picks them from the project and settings. */
  private fun moduleRepositories(): List<ArtifactRepository> {
    val settings = (project.gradle as GradleInternal).settings.dependencyResolutionManagement
    val own = project.repositories.toList()
    return when {
      settings.repositoriesMode.get() == RepositoriesMode.PREFER_SETTINGS -> settings.repositories.toList()
      else -> own.ifEmpty { settings.repositories.toList() }
    }
  }

  private fun fetchPoms(scope: Scope, ids: Set<ModuleCoordinates>): Map<ModuleCoordinates, File> {
    val result = scope.dependencies.createArtifactResolutionQuery().apply {
      ids.forEach { forModule(it.group, it.name, it.version) }
      withArtifacts(MavenModule::class.java, MavenPomArtifact::class.java)
    }.execute()
    return result.resolvedComponents.mapNotNull { component ->
      val id = (component.id as? ModuleComponentIdentifier)?.coordinates() ?: return@mapNotNull null
      val pom = component.getArtifacts(MavenPomArtifact::class.java).filterIsInstance<ResolvedArtifactResult>().firstOrNull()
      pom?.let { addFile(it); id to it.file }
    }.toMap()
  }

  private fun detached(scope: Scope, notations: List<String>, transitive: Boolean = true): Configuration {
    val dependencies = notations.map { notation ->
      scope.dependencies.create(notation).also { if (it is ModuleDependency && !transitive) it.isTransitive = false }
    }
    return scope.configurations.detachedConfiguration(*dependencies.toTypedArray())
  }

  private fun walk(root: ResolvedComponentResult): Set<ResolvedComponentResult> {
    val seen = LinkedHashSet<ResolvedComponentResult>()
    val queue = ArrayDeque(listOf(root))
    while (queue.isNotEmpty()) {
      val component = queue.removeFirst()
      if (seen.add(component)) {
        component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { queue += it.selected }
      }
    }
    return seen
  }

  private fun rootMessage(e: Throwable): String =
    generateSequence(e) { it.cause }.take(16).last().let { it.message ?: it.toString() }.lineSequence().first()

  private companion object {
    const val OS_ATTRIBUTE = "org.gradle.native.operatingSystem"
    val DYNAMIC_VERSION = Regex("""[\[\](),+]|^latest\.""")
    const val ARCH_ATTRIBUTE = "org.gradle.native.architecture"

    val externalFiles = org.gradle.api.Action<ArtifactView.ViewConfiguration> {
      componentFilter { it is ModuleComponentIdentifier }
      lenient(true)
    }
  }
}
