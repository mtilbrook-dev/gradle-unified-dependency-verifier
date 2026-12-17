package dev.tilbrook.gradle.verifier.internal

import dev.tilbrook.gradle.verifier.model.RepositoryKeys
import dev.tilbrook.gradle.verifier.model.RepositoryPins
import org.gradle.api.Action
import org.gradle.api.artifacts.dsl.RepositoryHandler
import org.gradle.api.artifacts.repositories.ArtifactRepository
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.internal.GradleInternal
import org.gradle.api.invocation.Gradle
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.FilteredModuleComponentRepository
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.ModuleComponentRepository
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.verification.DependencyVerificationOverride
import org.gradle.api.internal.artifacts.repositories.ArtifactResolutionDetails
import org.gradle.api.internal.artifacts.repositories.ResolutionAwareRepository
import org.gradle.api.internal.artifacts.repositories.descriptor.RepositoryDescriptor
import org.gradle.api.internal.artifacts.repositories.descriptor.UrlRepositoryDescriptor
import org.gradle.api.logging.Logging
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.internal.component.external.model.ExternalModuleComponentGraphResolveState
import org.gradle.internal.concurrent.Stoppable
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Every repository the build declares, so that the ids and names Gradle resolves with can be turned back into URLs.
 *
 * Resolvers and verification only carry an id, a hash of the repository's configuration. Resolution results only
 * carry a name, which is unique within one repository handler but not across them. Repositories are kept from the
 * moment they are added, because some plugins, Kotlin's Node.js setup among them, add one only while they resolve and
 * remove it again afterwards.
 */
internal abstract class RepositoryRegistry : BuildService<BuildServiceParameters.None> {
  private val repositories: MutableSet<ArtifactRepository> = ConcurrentHashMap.newKeySet()
  private val keys = ConcurrentHashMap<String, Key>()

  /** A null [value] is a repository without a URL. */
  private class Key(val value: String?)

  fun watch(handler: RepositoryHandler) {
    handler.configureEach { repositories += this }
  }

  /** The key of the repository with Gradle's [id], or null if it has no URL or is not known. */
  fun keyOf(id: String, rootDir: File): String? {
    keys[id]?.let { return it.value }
    // The id changes with the configuration, so a repository changed after this lookup is looked up again. One
    // that is not known yet may still be added, so that is not remembered.
    val descriptor = repositories.firstNotNullOfOrNull { descriptorOf(it)?.takeIf { d -> d.id == id } } ?: return null
    return keys.getOrPut(id) { Key(keyOf(descriptor, rootDir)) }.value
  }

  /** The key of the repositories called [name], if all of them have the same one. */
  fun keyOfName(name: String, rootDir: File): String? =
    repositories.mapNotNull(::descriptorOf).filter { it.name == name }.map { keyOf(it, rootDir) }.distinct().singleOrNull()

  /** Whether a repository with this [id] is known at all. */
  fun knows(id: String): Boolean = repositories.any { descriptorOf(it)?.id == id }

  companion object {
    private const val NAME = "unifiedDependencyVerifierRepositories"

    /** A build service because that is the one thing isolated projects may share. */
    fun of(gradle: Gradle): RepositoryRegistry =
      gradle.sharedServices.registerIfAbsent(NAME, RepositoryRegistry::class.java) {}.get()

    /**
     * The descriptor is what Gradle resolves with. Repositories that `plugins { }` adds to a buildscript wrap the ones
     * of `pluginManagement` and have no URL of their own, but pass on their descriptor.
     */
    fun descriptorOf(repository: ArtifactRepository): RepositoryDescriptor? =
      (repository as? ResolutionAwareRepository)?.descriptor

    fun keyOf(descriptor: RepositoryDescriptor, rootDir: File): String? =
      RepositoryKeys.of((descriptor as? UrlRepositoryDescriptor)?.url, rootDir)
  }
}

/**
 * Only lets a repository serve the modules that are pinned to it, plus every module that is not pinned.
 *
 * It wraps the repositories in front of the verifier, in the same type Gradle uses for `content { }` filters. That
 * type is also what Gradle consults when it picks a version from a range. A content filter declared through the
 * public API cannot be used instead: the repositories of `pluginManagement` are in use, and can no longer be
 * changed, once the settings plugin itself has been resolved.
 */
internal class RepositoryPinning(
  private val inner: DependencyVerificationOverride,
  /** Stopped with this, if this created it. */
  private val owned: Stoppable?,
  private val pins: RepositoryPins,
  private val registry: RepositoryRegistry,
  private val rootDir: File,
) : DependencyVerificationOverride, Stoppable {

  private val warned = ConcurrentHashMap.newKeySet<String>()

  override fun overrideDependencyVerification(
    original: ModuleComponentRepository<ExternalModuleComponentGraphResolveState>,
  ): ModuleComponentRepository<ExternalModuleComponentGraphResolveState> {
    val verified = inner.overrideDependencyVerification(original)
    val key = registry.keyOf(original.id, rootDir)
    if (key == null && warned.add(original.id)) {
      val reason = if (registry.knows(original.id)) "it has no URL" else "it was not declared in a repository handler the plugin can see"
      LOGGER.info("Repository '{}' serves no pinned module because {}", original.name, reason)
    }
    // Gradle only consults the outermost filter when it picks a version from a range, so a filter that is
    // already in place is applied here too.
    val existing = (original as? FilteredModuleComponentRepository)?.filterAction
    val filter = Action<ArtifactResolutionDetails> {
      existing?.execute(this)
      if (!pins.allows(moduleId.group, moduleId.name, componentId?.version, key)) {
        LOGGER.debug("Not looking for {} in repository '{}', it is pinned to another one", componentId ?: moduleId, original.name)
        notFound()
      }
    }
    return FilteredModuleComponentRepository(verified, filter)
  }

  override fun artifactsAccessed(displayName: String) = inner.artifactsAccessed(displayName)

  override fun verifiedArtifact(artifact: ResolvedArtifactResult): ResolvedArtifactResult = inner.verifiedArtifact(artifact)

  override fun buildFinished(model: GradleInternal) = inner.buildFinished(model)

  override fun stop() {
    owned?.stop()
  }

  private companion object {
    val LOGGER = Logging.getLogger(RepositoryPinning::class.java)
  }
}
