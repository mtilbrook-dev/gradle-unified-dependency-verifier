package dev.tilbrook.gradle.verifier.internal

import dev.tilbrook.gradle.verifier.VerifierOptions
import org.gradle.api.GradleException
import org.gradle.api.internal.DocumentationRegistry
import org.gradle.api.internal.GradleInternal
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.ExternalModuleComponentResolverFactory
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.StartParameterResolutionOverride
import org.gradle.api.internal.artifacts.ivyservice.ivyresolve.verification.DependencyVerificationOverride
import org.gradle.api.internal.artifacts.ivyservice.modulecache.ModuleRepositoryCacheProvider
import org.gradle.api.internal.artifacts.ivyservice.resolveengine.artifact.ResolvedArtifactSetResolver
import org.gradle.api.internal.artifacts.verification.signatures.SignatureVerificationServiceFactory
import org.gradle.api.internal.properties.GradleProperties
import org.gradle.internal.Factory
import org.gradle.internal.concurrent.Stoppable
import org.gradle.internal.event.ListenerManager
import org.gradle.internal.hash.ChecksumService
import org.gradle.internal.operations.BuildOperationExecutor
import org.gradle.internal.resource.local.FileResourceListener
import org.gradle.internal.build.BuildModelLifecycleListener
import org.gradle.util.GradleVersion
import org.gradle.util.internal.BuildCommencedTimeProvider
import java.io.File

/**
 * The only place that touches how Gradle wires dependency verification.
 *
 * Gradle decides what to verify against when the first dependency of a build is resolved, which is
 * the settings plugin itself, and offers no hook to change it afterwards. The decision is an object
 * held by two build scoped services. Replacing it there, before any project is configured, makes
 * Gradle's own verifier use metadata derived from the module lockfiles.
 */
internal class GradleVerification(private val gradle: GradleInternal) {

  /** Makes Gradle verify against `verification-metadata.xml` and the keyring found in [gradleDir]. */
  fun enforce(gradleDir: File): Unit = guarded("enforce dependency verification") {
    val services = gradle.services
    val verifier = StartParameterResolutionOverride(gradle.startParameter, gradleDir).dependencyVerificationOverride(
      services.get(BuildOperationExecutor::class.java),
      services.get(ChecksumService::class.java),
      services.get(SignatureVerificationServiceFactory::class.java),
      services.get(DocumentationRegistry::class.java),
      services.get(BuildCommencedTimeProvider::class.java),
      Factory { services.get(GradleProperties::class.java) },
      services.get(FileResourceListener::class.java),
    )
    install(verifier)
  }

  /** Observes every file Gradle resolves instead of verifying it. */
  fun record(keyringDir: File, keyServers: List<String>): ArtifactRecorder = guarded("record dependencies") {
    ArtifactRecorder(
      checksums = gradle.services.get(ChecksumService::class.java),
      operations = gradle.services.get(BuildOperationExecutor::class.java),
      signatures = SignatureReader(gradle.services, keyringDir, keyServers),
    ).also(::install)
  }

  private fun install(override: DependencyVerificationOverride) {
    val resolvers = gradle.services.get(ExternalModuleComponentResolverFactory::class.java)
    replace(resolvers, DependencyVerificationOverride::class.java, override)
    replace(gradle.services.get(ResolvedArtifactSetResolver::class.java), DependencyVerificationOverride::class.java, override)
    // Builds of one build tree share an in-memory artifact cache in front of the verifier. Whatever the
    // settings plugin or an included build resolved first would never be verified here.
    val shared = gradle.services.get(ModuleRepositoryCacheProvider::class.java)
    val isolated = ModuleRepositoryCacheProvider(shared.persistentCaches, shared.inMemoryOnlyCaches)
    replace(resolvers, ModuleRepositoryCacheProvider::class.java, isolated)
    if (override is Stoppable) {
      gradle.services.get(ListenerManager::class.java).addListener(object : BuildModelLifecycleListener {
        override fun beforeModelDiscarded(model: GradleInternal, buildFailed: Boolean) = override.stop()
      })
    }
  }

  private fun <T : Any> replace(owner: Any, type: Class<T>, value: T) {
    val field = owner.javaClass.declaredFields.single { it.type == type }
    field.isAccessible = true
    field.set(owner, value)
    check(field.get(owner) === value) { "${owner.javaClass.simpleName} kept its original ${type.simpleName}" }
  }

  /** Fails closed: a Gradle version that moved these internals must not build unverified. */
  private fun <T> guarded(action: String, block: () -> T): T =
    try {
      block()
    } catch (e: Exception) {
      throw unsupported(action, e)
    } catch (e: LinkageError) {
      throw unsupported(action, e)
    }

  private fun unsupported(action: String, cause: Throwable) = GradleException(
    "Cannot $action on Gradle ${GradleVersion.current().version}: ${cause.message}. " +
      "Set ${VerifierOptions.VERIFICATION}=false to build without dependency verification.",
    cause,
  )
}
