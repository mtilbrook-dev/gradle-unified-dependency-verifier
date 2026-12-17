package dev.tilbrook.gradle.verifier.model

import java.io.File
import java.net.URI

/** How a repository is named in a lockfile: its URL, written the same way on every machine. */
object RepositoryKeys {
  /**
   * A trailing slash is dropped. A directory in the build is written relative to it, as `file:libs/repo`, and one in the
   * home directory as `file:~/.m2/repository`, so that checkouts in other places agree. Null when there is no URL.
   */
  fun of(url: URI?, rootDir: File, homeDir: File? = System.getProperty("user.home")?.let(::File)): String? {
    if (url == null) return null
    if (url.scheme == "file") {
      // A URI is always absolute, a File need not be. On Windows "/work" lacks the drive that its URI has.
      fun absolute(file: File) = file.toPath().toAbsolutePath().normalize()
      val path = absolute(File(url))
      val root = absolute(rootDir)
      if (path.startsWith(root)) return "file:" + root.relativize(path).toString().replace(File.separatorChar, '/').ifEmpty { "." }
      val home = homeDir?.let(::absolute)
      if (home != null && path.startsWith(home)) return "file:~/" + home.relativize(path).toString().replace(File.separatorChar, '/')
    }
    return url.normalize().toString().trimEnd('/')
  }
}

/**
 * Which repositories each locked component may be served by, the union over all modules.
 *
 * A version that no lockfile mentions may come from the repositories of the module's other versions, so that a
 * version range is not looked up anywhere else either. A component that some lockfile records without a repository
 * is not pinned, nor are other versions of its module.
 */
class RepositoryPins private constructor(
  /** Null for a component that is not pinned. */
  private val versions: Map<ModuleCoordinates, Set<String>?>,
  private val modules: Map<Pair<String, String>, Set<String>?>,
) {
  val isEmpty: Boolean get() = modules.values.all { it == null }

  /** Whether [repository], a key of [RepositoryKeys] or null for one that has none, may serve the module or version. */
  fun allows(group: String, name: String, version: String?, repository: String?): Boolean {
    val module = group to name
    if (module !in modules) return true
    val key = version?.let { ModuleCoordinates(group, name, it) }
    val allowed = if (key != null && key in versions) versions[key] else modules[module]
    return allowed == null || repository in allowed
  }

  companion object {
    fun of(lockfiles: Collection<ModuleLockfile>): RepositoryPins {
      val versions = HashMap<ModuleCoordinates, Set<String>?>()
      lockfiles.flatMap { it.components }.forEach { component ->
        val own = component.repositories.takeIf { it.isNotEmpty() }
        versions[component.id] = when {
          component.id !in versions -> own
          else -> versions[component.id]?.let { known -> own?.let { known + it } }
        }
      }
      val modules = HashMap<Pair<String, String>, Set<String>?>()
      versions.forEach { (id, repositories) ->
        val module = id.group to id.name
        modules[module] = when {
          module !in modules -> repositories
          else -> modules[module]?.let { known -> repositories?.let { known + it } }
        }
      }
      return RepositoryPins(versions, modules)
    }
  }
}
