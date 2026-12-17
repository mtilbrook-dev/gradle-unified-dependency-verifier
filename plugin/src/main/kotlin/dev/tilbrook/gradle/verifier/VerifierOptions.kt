package dev.tilbrook.gradle.verifier

import dev.tilbrook.gradle.verifier.host.Host
import dev.tilbrook.gradle.verifier.host.HostOs
import org.gradle.api.GradleException
import org.gradle.api.provider.ProviderFactory
import java.io.Serializable

/** Everything that can be configured, read once from Gradle properties when settings are evaluated. */
data class VerifierOptions(
  val locking: Boolean,
  val verification: Boolean,
  /** Whether locked components are only looked up in the repositories that served them. */
  val repositories: Boolean,
  /** Whether a build without any module lockfile fails instead of enforcing nothing. */
  val requireLockfiles: Boolean,
  val signatures: Boolean,
  val ignoredConfigurations: String?,
  val keyServers: List<String>,
  val currentHost: Host,
  val hosts: List<Host>,
  val generating: Boolean,
) : Serializable {

  val enforcing: Boolean get() = !generating && (locking || verification || repositories)

  /** Whether repositories have to be known by URL, to record where components come from or to pin them there. */
  val watchesRepositories: Boolean get() = generating || (enforcing && repositories)

  /** The options of a build that has no module lockfile yet and does not require one. */
  fun dormant(): VerifierOptions = copy(locking = false, verification = false, repositories = false)

  fun isIgnored(configuration: String): Boolean =
    ignoredConfigurations != null && Regex(ignoredConfigurations).matches(configuration)

  companion object {
    const val PREFIX = "dev.tilbrook.dependencyVerifier"
    const val ENABLED = "$PREFIX.enabled"
    const val LOCKING = "$PREFIX.locking"
    const val VERIFICATION = "$PREFIX.verification"
    const val REPOSITORIES = "$PREFIX.repositories"
    const val REQUIRE_LOCKFILES = "$PREFIX.requireLockfiles"
    const val SIGNATURES = "$PREFIX.signatures"
    const val WINDOWS = "$PREFIX.windows"
    const val KEY_SERVERS = "$PREFIX.keyServers"
    const val HOST = "$PREFIX.host"
    const val IGNORED_CONFIGURATIONS = "$PREFIX.ignoredConfigurations"

    /**
     * Gradle's own default also lists the SKS pool and pgp.mit.edu, which are gone. It tries servers in
     * random order for five seconds in total and then remembers the key as missing for a day, so
     * a single dead server makes published keys disappear at random.
     */
    private val DEFAULT_KEY_SERVERS = listOf("https://keyserver.ubuntu.com", "https://keys.openpgp.org")

    const val GENERATE_TASK = "generateModuleLockfile"
    const val VALIDATE_TASK = "configureModuleLockValidation"
    const val MERGE_TASK = "mergeModuleLockfiles"

    fun from(providers: ProviderFactory, taskNames: List<String>): VerifierOptions {
      fun flag(name: String, default: Boolean): Boolean {
        val raw = providers.gradleProperty(name).orNull ?: return default
        // A typo must not silently switch enforcement off.
        return raw.trim().lowercase().toBooleanStrictOrNull()
          ?: throw GradleException("Gradle property '$name' must be 'true' or 'false' but was '$raw'")
      }
      val enabled = flag(ENABLED, true)
      val host = providers.gradleProperty(HOST).orNull?.let(Host::parse) ?: Host.current()
      val windows = flag(WINDOWS, false)
      val hosts = Host.all().filter { it.os != HostOs.WINDOWS || windows || host.os == HostOs.WINDOWS }
      return VerifierOptions(
        locking = enabled && flag(LOCKING, true),
        verification = enabled && flag(VERIFICATION, true),
        repositories = enabled && flag(REPOSITORIES, true),
        requireLockfiles = flag(REQUIRE_LOCKFILES, isCi(providers.environmentVariable("CI").orNull)),
        signatures = flag(SIGNATURES, true),
        ignoredConfigurations = providers.gradleProperty(IGNORED_CONFIGURATIONS).orNull,
        keyServers = providers.gradleProperty(KEY_SERVERS).orNull?.split(',')?.map(String::trim)?.filter(String::isNotEmpty)
          ?: DEFAULT_KEY_SERVERS,
        currentHost = host,
        hosts = hosts.sorted(),
        generating = taskNames.any(::isGenerateTask),
      )
    }

    /** GitHub Actions, GitLab CI, CircleCI, Buildkite, Bitbucket Pipelines and others set `CI`, mostly to `true`. */
    internal fun isCi(value: String?): Boolean = value != null && value.trim().lowercase() !in setOf("", "false", "0")

    /** Accepts `:app:generateModuleLockfile` and Gradle's camel case abbreviations such as `gML` or `genModLock`. */
    internal fun isGenerateTask(taskName: String): Boolean {
      val name = taskName.substringAfterLast(':')
      if (name == GENERATE_TASK) return true
      val humps = Regex("[A-Z]?[a-z0-9]*").findAll(name).map { it.value }.filter { it.isNotEmpty() }.toList()
      val target = Regex("[A-Z]?[a-z0-9]+").findAll(GENERATE_TASK).map { it.value }.toList()
      return humps.size in 2..target.size && humps.joinToString("") == name &&
        humps.zip(target).all { (hump, word) -> word.startsWith(hump) }
    }
  }
}
