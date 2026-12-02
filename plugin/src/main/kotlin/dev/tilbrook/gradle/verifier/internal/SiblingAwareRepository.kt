package dev.tilbrook.gradle.verifier.internal

import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.ModuleComponentRepository
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.ModuleComponentRepositoryAccess
import org.gradle.internal.component.external.model.DefaultModuleComponentArtifactIdentifier
import org.gradle.internal.component.external.model.DefaultModuleComponentArtifactMetadata
import org.gradle.internal.component.external.model.ExternalModuleComponentGraphResolveState
import org.gradle.internal.component.external.model.ModuleComponentArtifactIdentifier
import org.gradle.internal.component.model.ComponentArtifactMetadata
import org.gradle.internal.component.model.ModuleSources
import org.gradle.internal.resolve.result.BuildableArtifactFileResolveResult
import org.gradle.internal.resolve.result.DefaultBuildableArtifactFileResolveResult

private typealias State = ExternalModuleComponentGraphResolveState

/**
 * Remembers which repository served a file, so that its counterparts for other hosts can be requested from
 * the same place later. Asking a project instead is not enough: some plugins, Kotlin's Node.js setup
 * among them, only declare their repository while they resolve.
 */
internal class SiblingAwareRepository(
  private val delegate: ModuleComponentRepository<State>,
  private val onResolved: (ModuleComponentArtifactIdentifier, SiblingFetcher) -> Unit,
) : ModuleComponentRepository<State> by delegate {

  override fun getLocalAccess(): ModuleComponentRepositoryAccess<State> = Access(delegate.localAccess)

  override fun getRemoteAccess(): ModuleComponentRepositoryAccess<State> = Access(delegate.remoteAccess)

  private inner class Access(private val access: ModuleComponentRepositoryAccess<State>) :
    ModuleComponentRepositoryAccess<State> by access {

    override fun resolveArtifact(
      artifact: ComponentArtifactMetadata,
      moduleSources: ModuleSources,
      result: BuildableArtifactFileResolveResult,
    ) {
      access.resolveArtifact(artifact, moduleSources, result)
      val id = artifact.id
      if (result.hasResult() && result.isSuccessful && id is ModuleComponentArtifactIdentifier) {
        onResolved(id, SiblingFetcher(delegate, artifact, id.componentIdentifier, moduleSources))
      }
    }
  }
}

internal class SiblingFetcher(
  private val repository: ModuleComponentRepository<State>,
  private val artifact: ComponentArtifactMetadata,
  private val component: ModuleComponentIdentifier,
  private val sources: ModuleSources,
) {
  /** Downloads the file with another classifier. Its id is returned if the repository has it. */
  fun fetch(classifier: String, extension: String): ModuleComponentArtifactIdentifier? {
    val id = DefaultModuleComponentArtifactIdentifier(component, artifact.name.name, extension, extension, classifier)
    val sibling = DefaultModuleComponentArtifactMetadata(id)
    val local = DefaultBuildableArtifactFileResolveResult()
    repository.localAccess.resolveArtifact(sibling, sources, local)
    if (local.hasResult()) return id.takeIf { local.isSuccessful }
    val remote = DefaultBuildableArtifactFileResolveResult()
    repository.remoteAccess.resolveArtifact(sibling, sources, remote)
    return id.takeIf { remote.hasResult() && remote.isSuccessful }
  }
}
