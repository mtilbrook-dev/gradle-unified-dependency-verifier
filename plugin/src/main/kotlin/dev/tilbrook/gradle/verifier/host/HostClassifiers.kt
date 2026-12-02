package dev.tilbrook.gradle.verifier.host

import dev.tilbrook.gradle.verifier.model.ModuleCoordinates

/**
 * Native tools are published as one file per host, told apart by classifier. A configuration only
 * ever selects the file for the current host, the others have to be asked for by name.
 */
internal object HostClassifiers {
  private val ARCHIVES = listOf("tar.gz", "tar.xz", "tar.bz2", "tgz")
  private val METADATA = setOf("pom", "module", "xml")

  data class Sibling(val classifier: String, val extension: String)

  /** Where the counterparts of [file] may be published for the other [hosts]. */
  fun siblings(component: ModuleCoordinates, file: String, hosts: List<Host>): List<Sibling> {
    val stem = "${component.name}-${component.version}-"
    val suffix = file.removePrefix(stem)
    val extension = ARCHIVES.firstOrNull { suffix.endsWith(".$it") } ?: suffix.substringAfterLast('.', "")
    if (suffix == file || extension.isEmpty() || extension in METADATA) return emptyList()
    val classifier = suffix.removeSuffix(".$extension")
    val name = HostName.parse(classifier) ?: return emptyList()
    return hosts.flatMap { host ->
      // Archives for Windows are usually zip files where the others are tarballs, and the reverse.
      val extensions = when {
        extension in ARCHIVES -> listOf(extension, "zip")
        extension == "zip" -> listOf("zip", "tar.gz")
        else -> listOf(extension)
      }
      name.candidatesFor(host).flatMap { candidate -> extensions.map { Sibling(candidate, it) } }
    }.distinct() - Sibling(classifier, extension)
  }
}
