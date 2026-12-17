package dev.tilbrook.gradle.verifier

import dev.tilbrook.gradle.verifier.internal.ArtifactRecorder
import dev.tilbrook.gradle.verifier.internal.GradleVerification
import dev.tilbrook.gradle.verifier.internal.Keyring
import dev.tilbrook.gradle.verifier.internal.RepositoryRegistry
import dev.tilbrook.gradle.verifier.model.InvalidModuleLockfileException
import dev.tilbrook.gradle.verifier.model.LockedComponent
import dev.tilbrook.gradle.verifier.model.LockedFile
import dev.tilbrook.gradle.verifier.model.ModuleCoordinates
import dev.tilbrook.gradle.verifier.model.ModuleLockfile
import org.gradle.api.initialization.Settings
import org.gradle.api.invocation.Gradle
import org.gradle.api.internal.GradleInternal
import org.gradle.api.logging.Logging
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.internal.build.BuildModelLifecycleListener
import org.gradle.internal.event.ListenerManager
import java.io.File

internal abstract class GeneratorSessionService : BuildService<BuildServiceParameters.None> {
  @Volatile
  var session: GeneratorSession? = null
}

/** State shared by the generate tasks of one build invocation. */
internal class GeneratorSession(
  val layout: VerifierLayout,
  val recorder: ArtifactRecorder,
  private val options: VerifierOptions,
  private val modules: Map<String, File>,
) {
  /** Captured files from before this build, saved because the root module's lockfile gets rewritten. */
  private val previouslyCaptured: List<LockedComponent> = readRoot()?.components.orEmpty()
    .filter { ModuleLockfile.CAPTURED in it.tooling }

  @Volatile
  private var rootGenerated = false

  fun write(path: String, dir: File, lockfile: ModuleLockfile) {
    val target = layout.moduleLockfile(dir)
    val content = lockfile.render()
    if (!target.isFile || target.readText() != content) target.writeText(content)
    if (path == ":") rootGenerated = true
    recorder.exportKeyring(layout.keyring)
    LOGGER.lifecycle("Wrote {} components to {}", lockfile.components.size, target)
  }

  private fun finish() {
    captureRest()
    if (recorder.unknownKeys.isNotEmpty()) {
      LOGGER.warn(
        "{} PGP keys could not be obtained. Files they signed are verified by checksum only (pgp-unknown). " +
          "Add --refresh-keys to look them up again:\n  {}",
        recorder.unknownKeys.size, recorder.unknownKeys.joinToString("\n  "),
      )
    }
    if (recorder.unknownRepositories.isNotEmpty()) {
      LOGGER.warn(
        "Some files came from repositories that are not declared in settings, in a project or in a buildscript block. " +
          "They are not pinned to a repository:\n  {}",
        recorder.unknownRepositories.joinToString("\n  "),
      )
    }
    if (recorder.failedFiles.isNotEmpty()) {
      LOGGER.warn(
        "The PGP signature of these files is WRONG, review them before committing (pgp-failed):\n  {}",
        recorder.failedFiles.joinToString("\n  "),
      )
    }
  }

  /**
   * Plugins resolve files through detached configurations that no module can enumerate, and Gradle
   * reads plugin markers and losing versions on the way. Whatever was resolved but belongs to no module is
   * kept by the root module.
   */
  private fun captureRest() {
    val root = readRoot() ?: return
    val parsed = modules.mapNotNull { (path, dir) ->
      layout.moduleLockfile(dir).takeIf(File::isFile)?.let { path to ModuleLockfile.parse(it.readText(), it.path) }
    }
    val known = parsed.flatMap { (_, lockfile) ->
      lockfile.components.filter { ModuleLockfile.CAPTURED !in it.tooling }
        .flatMap { component -> component.files.map { ArtifactRecorder.FileKey(component.id, it.name) } }
    }.toSet()
    recorder.resolveSiblings(recorder.keys() - known, options.hosts)
    val captured = recorder.lock(recorder.keys() - known)

    val files = sortedMapOf<ModuleCoordinates, MutableMap<String, LockedFile>>()
    val repositories = sortedMapOf<ModuleCoordinates, MutableSet<String>>()
    val seenNow = captured.keys.groupBy({ it.component.group to it.component.name }, { it.component.version })
    previouslyCaptured.forEach { component ->
      val versions = seenNow[component.id.group to component.id.name]
      // Forget versions that were replaced, keep the ones this invocation had no reason to resolve.
      if (versions == null || component.id.version in versions) {
        val kept = component.files.filter { ArtifactRecorder.FileKey(component.id, it.name) !in known }
        kept.forEach { files.getOrPut(component.id, ::sortedMapOf)[it.name] = it }
        if (kept.isNotEmpty()) repositories.getOrPut(component.id, ::sortedSetOf) += component.repositories
      }
    }
    captured.forEach { (key, file) ->
      files.getOrPut(key.component, ::sortedMapOf)[key.name] = file
      repositories.getOrPut(key.component, ::sortedSetOf) += recorder.repositoriesOf(key.component)
    }

    val own = root.components.map { if (rootGenerated) it else it.withoutCaptured() }.filter { it.files.isNotEmpty() || it.locked.isNotEmpty() }
    val merged = own.associateByTo(sortedMapOf()) { it.id }
    files.forEach { (id, extra) ->
      val existing = merged[id] ?: LockedComponent(id)
      merged[id] = existing.copy(
        tooling = existing.tooling + ModuleLockfile.CAPTURED,
        repositories = existing.repositories + repositories[id].orEmpty(),
        files = (existing.files.associateBy { it.name } + extra).values.toList(),
      )
    }
    val target = layout.moduleLockfile(modules.getValue(":"))
    val content = root.copy(components = merged.values.toList()).render()
    if (target.readText() != content) target.writeText(content)
    recorder.exportKeyring(layout.keyring)
  }

  /** A component can be captured and used by the root module at once, in which case only the marker goes. */
  private fun LockedComponent.withoutCaptured(): LockedComponent = when {
    ModuleLockfile.CAPTURED !in tooling -> this
    tooling.size > 1 || locked.isNotEmpty() -> copy(tooling = tooling - ModuleLockfile.CAPTURED)
    else -> copy(tooling = emptySet(), files = emptyList())
  }

  private fun readRoot(): ModuleLockfile? {
    val file = layout.moduleLockfile(modules.getValue(":"))
    if (!file.isFile) return null
    return try {
      ModuleLockfile.parse(file.readText(), file.path)
    } catch (e: InvalidModuleLockfileException) {
      LOGGER.warn("Ignoring the previous lockfile because it cannot be read: {}", e.message)
      null
    }
  }

  companion object {
    private const val NAME = "unifiedDependencyVerifierSession"

    /** A build service because that is the one thing isolated projects may share. */
    fun of(gradle: Gradle): GeneratorSession =
      checkNotNull(sessionOf(gradle).session) { "The generator session was not started by the settings plugin" }

    private fun sessionOf(gradle: Gradle): GeneratorSessionService =
      gradle.sharedServices.registerIfAbsent(NAME, GeneratorSessionService::class.java) {}.get()

    private val LOGGER = Logging.getLogger(GeneratorSession::class.java)

    fun start(settings: Settings, options: VerifierOptions, layout: VerifierLayout, modules: Map<String, File>, verification: GradleVerification) {
      val gradle = settings.gradle as GradleInternal
      // Registered before the recorder, whose own listener closes the signature service.
      var session: GeneratorSession? = null
      gradle.services.get(ListenerManager::class.java).addListener(object : BuildModelLifecycleListener {
        override fun beforeModelDiscarded(model: GradleInternal, buildFailed: Boolean) {
          if (!buildFailed) session?.finish()
        }
      })
      // Keys already in the keyring need no key server. Read first, so that a damaged keyring is reported as such
      // rather than by Gradle.
      Keyring.read(layout.keyring)
      val keyringDir = layout.workDir.resolve("generate")
      LockProjector(options, layout).projectKeyring(keyringDir)
      val recorder = verification.record(
        keyringDir,
        options.keyServers.takeUnless { settings.startParameter.isOffline }.orEmpty(),
        RepositoryRegistry.of(gradle),
        layout.rootDir,
      )
      session = GeneratorSession(layout, recorder, options, modules)
      sessionOf(gradle).session = session
    }
  }
}
