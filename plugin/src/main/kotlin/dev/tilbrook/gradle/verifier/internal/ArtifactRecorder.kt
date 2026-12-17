package dev.tilbrook.gradle.verifier.internal

import dev.tilbrook.gradle.verifier.host.Host
import dev.tilbrook.gradle.verifier.host.HostClassifiers
import dev.tilbrook.gradle.verifier.host.HostName
import dev.tilbrook.gradle.verifier.model.LockedFile
import dev.tilbrook.gradle.verifier.model.ModuleCoordinates
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.DependencyVerifyingModuleComponentRepository
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.ModuleComponentRepository
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.verification.ArtifactVerificationOperation
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.verification.DependencyVerificationOverride
import org.gradle.internal.Factory
import org.gradle.internal.component.external.model.ExternalModuleComponentGraphResolveState
import org.gradle.internal.component.external.model.ModuleComponentArtifactIdentifier
import org.gradle.internal.concurrent.Stoppable
import org.gradle.internal.hash.ChecksumService
import org.gradle.internal.operations.BuildOperationContext
import org.gradle.internal.operations.BuildOperationDescriptor
import org.gradle.internal.operations.BuildOperationExecutor
import org.gradle.internal.operations.RunnableBuildOperation
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Takes the place of Gradle's verifier while lockfiles are generated. Because it sits exactly where
 * verification happens, it sees every file that verification will later ask about: artifacts, POMs,
 * parent POMs, BOMs, module metadata and the metadata of versions that lost conflict resolution.
 */
internal class ArtifactRecorder(
  private val checksums: ChecksumService,
  private val operations: BuildOperationExecutor,
  private val signatures: SignatureReader,
  private val registry: RepositoryRegistry,
  private val rootDir: File,
) : DependencyVerificationOverride, ArtifactVerificationOperation, Stoppable {

  data class FileKey(val component: ModuleCoordinates, val name: String)

  private class Recorded(val metadata: Boolean, val file: File, val signature: Factory<File>)

  private val recorded = ConcurrentHashMap<FileKey, Recorded>()
  private val locked = ConcurrentHashMap<FileKey, LockedFile>()
  private val fetchers = ConcurrentHashMap<FileKey, SiblingFetcher>()
  private val repositoryIds = ConcurrentHashMap<ModuleCoordinates, MutableSet<String>>()
  private val repositoryNames = ConcurrentHashMap<String, String>()
  private val unknown: MutableSet<String> = ConcurrentHashMap.newKeySet()

  override fun overrideDependencyVerification(
    original: ModuleComponentRepository<ExternalModuleComponentGraphResolveState>,
  ): ModuleComponentRepository<ExternalModuleComponentGraphResolveState> =
    SiblingAwareRepository(DependencyVerifyingModuleComponentRepository(original, this, true)) { artifact, fetcher ->
      fetchers.putIfAbsent(keyOf(artifact), fetcher)
    }

  override fun onArtifact(
    kind: ArtifactVerificationOperation.ArtifactKind,
    artifact: ModuleComponentArtifactIdentifier,
    mainFile: File,
    signatureFile: Factory<File>,
    repositoryName: String,
    repositoryId: String,
  ) {
    val metadata = kind == ArtifactVerificationOperation.ArtifactKind.METADATA
    val key = keyOf(artifact)
    recorded.putIfAbsent(key, Recorded(metadata, mainFile, signatureFile))
    repositoryIds.computeIfAbsent(key.component) { ConcurrentHashMap.newKeySet() } += repositoryId
    repositoryNames.putIfAbsent(repositoryId, repositoryName)
  }

  /**
   * The repositories that served [component] anywhere in this build. Which ones that are depends on what else the
   * build resolved, so modules take theirs from their own resolution results, and only captured files use this.
   */
  fun repositoriesOf(component: ModuleCoordinates): Set<String> =
    repositoryIds[component].orEmpty().let(::repositoryKeys)

  /** Turns Gradle's repository ids into keys of the lockfile. Repositories without a URL are left out. */
  private fun repositoryKeys(ids: Collection<String>): Set<String> = ids.mapNotNullTo(sortedSetOf()) { id ->
    registry.keyOf(id, rootDir).also { if (it == null && !registry.knows(id)) unknown += repositoryNames[id] ?: id }
  }

  /** Names of repositories that served something but were not declared in a repository handler the plugin watches. */
  val unknownRepositories: Set<String> get() = unknown.toSortedSet()

  fun keys(): Set<FileKey> = recorded.keys.toSet()

  fun metadataKeys(component: ModuleCoordinates): List<FileKey> =
    recorded.entries.filter { it.value.metadata && it.key.component == component }.map { it.key }

  fun keysOf(component: ModuleCoordinates): List<FileKey> = recorded.keys.filter { it.component == component }

  fun pomFile(component: ModuleCoordinates): File? =
    recorded.entries.firstOrNull { it.key.component == component && it.key.name.endsWith(".pom") }?.value?.file

  /** Downloads the counterparts of native files for the other hosts and returns the ones that exist. */
  fun resolveSiblings(keys: Collection<FileKey>, hosts: List<Host>): Set<FileKey> {
    val found = ConcurrentHashMap.newKeySet<FileKey>()
    parallel("Resolve hosts of", keys.filter { fetchers.containsKey(it) }) { key ->
      HostClassifiers.siblings(key.component, key.name, hosts).forEach { sibling ->
        fetchers.getValue(key).fetch(sibling.classifier, sibling.extension)?.let { found += keyOf(it) }
      }
    }
    return found
  }

  /** Computes checksums and checks signatures, in parallel because each signature is a download. */
  fun lock(keys: Collection<FileKey>): Map<FileKey, LockedFile> {
    parallel("Lock", keys.filter { !locked.containsKey(it) && recorded.containsKey(it) }) { key ->
      locked[key] = lock(key, recorded.getValue(key))
    }
    return keys.mapNotNull { key -> locked[key]?.let { key to it } }.toMap()
  }

  private fun parallel(action: String, keys: Collection<FileKey>, block: (FileKey) -> Unit) {
    operations.runAll<RunnableBuildOperation> {
      keys.forEach { key ->
        add(object : RunnableBuildOperation {
          override fun run(context: BuildOperationContext) = block(key)

          override fun description(): BuildOperationDescriptor.Builder =
            BuildOperationDescriptor.displayName("$action ${key.component} ${key.name}")
        })
      }
    }
  }

  private fun lock(key: FileKey, recorded: Recorded): LockedFile {
    val signature = recorded.signature.create()?.let { signatures.read(recorded.file, it) }
    val stem = "${key.component.name}-${key.component.version}"
    // Either the classifier or the module itself can be specific to a host.
    val host = HostName.parse(key.name.substringAfter(stem, "").substringBefore(".tar")) ?: HostName.parse(key.component.name)
    return LockedFile(
      name = key.name,
      sha256 = checksums.sha256(recorded.file).toString(),
      pgp = signature?.verified.orEmpty(),
      unknownPgp = signature?.unknown.orEmpty(),
      failedPgp = signature?.failed.orEmpty(),
      host = host?.let { name -> name.os.id + name.arch?.let { "-${it.id}" }.orEmpty() },
    )
  }

  val unknownKeys: Set<String> get() = signatures.unknownKeys.toSortedSet()
  val failedFiles: Set<String> get() = signatures.failedFiles.toSortedSet()

  fun exportKeyring(file: File) = signatures.exportKeyring(file)

  override fun stop() = signatures.stop()

  companion object {
    fun keyOf(artifact: ModuleComponentArtifactIdentifier) =
      FileKey(artifact.componentIdentifier.coordinates(), artifact.fileName)
  }
}

internal fun ModuleComponentIdentifier.coordinates() = ModuleCoordinates(group, module, version)
