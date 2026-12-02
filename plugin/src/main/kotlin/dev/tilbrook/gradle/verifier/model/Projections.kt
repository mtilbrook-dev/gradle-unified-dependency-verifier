package dev.tilbrook.gradle.verifier.model

import dev.tilbrook.gradle.verifier.host.Host
import java.io.File
import java.util.TreeMap
import java.util.TreeSet
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Element

/** Translations of [ModuleLockfile] into the formats Gradle itself reads. */
internal object Projections {

  /** Gradle's native lock state for one module, limited to what resolves on [host]. */
  fun gradleLockfile(lockfile: ModuleLockfile, host: Host): String {
    val locked = lockfile.lockedOn(host)
    return nativeLockfile(
      entries = locked.entries.flatMap { (configuration, ids) -> ids.map { it to configuration } },
      empty = locked.filterValues { it.isEmpty() }.keys,
      header = "# Derived from ${ModuleLockfile.FILE_NAME} of ${lockfile.module} for $host. Do not edit.",
    )
  }

  /**
   * All modules in Gradle's native lock format. Configurations are qualified with their module
   * because the same name exists in many modules. Every host is included.
   */
  fun mergedLockfile(lockfiles: Collection<ModuleLockfile>): String {
    fun qualify(module: String, configuration: String) = "${module.trimEnd(':')}:$configuration"
    val entries = lockfiles.flatMap { lockfile ->
      lockfile.components.flatMap { component ->
        component.locked.map { component.id to qualify(lockfile.module, it.name) }
      }
    }
    val all = lockfiles.flatMapTo(TreeSet()) { lockfile ->
      lockfile.configurations.map { qualify(lockfile.module, it) }
    }
    return nativeLockfile(
      entries = entries,
      empty = all - entries.map { it.second }.toSet(),
      header = "# Merged from every ${ModuleLockfile.FILE_NAME}. Do not edit.\n# Regenerate with: ./gradlew mergeModuleLockfiles",
    )
  }

  private fun nativeLockfile(
    entries: List<Pair<ModuleCoordinates, String>>,
    empty: Collection<String>,
    header: String,
  ): String = buildString {
    appendLine(header)
    val byId = TreeMap<ModuleCoordinates, TreeSet<String>>()
    entries.forEach { (id, configuration) -> byId.getOrPut(id) { TreeSet() }.add(configuration) }
    byId.forEach { (id, configurations) -> appendLine("$id=${configurations.joinToString(",")}") }
    appendLine("empty=${empty.sorted().joinToString(",")}")
  }

  /**
   * Gradle's native verification metadata for the whole build.
   *
   * [base] is the project's own `gradle/verification-metadata.xml`, if it has one. Its configuration
   * and components stay in effect next to the ones that come from module lockfiles.
   */
  fun verificationMetadata(
    lockfiles: Collection<ModuleLockfile>,
    signatures: Boolean,
    useKeyServers: Boolean,
    trustSources: Boolean,
    base: File?,
  ): String {
    val factory = DocumentBuilderFactory.newInstance().apply {
      setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
      isNamespaceAware = false
    }
    val document = if (base != null) factory.newDocumentBuilder().parse(base) else factory.newDocumentBuilder().newDocument()
    val root = document.documentElement ?: document.createElement("verification-metadata").also {
      it.setAttribute("xmlns", "https://schema.gradle.org/dependency-verification")
      document.appendChild(it)
    }

    fun Element.child(name: String): Element {
      val nodes = childNodes
      for (i in 0 until nodes.length) {
        (nodes.item(i) as? Element)?.takeIf { it.tagName == name }?.let { return it }
      }
      return document.createElement(name).also(::appendChild)
    }

    fun Element.add(name: String, vararg attributes: Pair<String, String>): Element =
      document.createElement(name).also { element ->
        attributes.forEach { (key, value) -> element.setAttribute(key, value) }
        appendChild(element)
      }

    val configuration = root.child("configuration")
    configuration.child("verify-metadata").apply { if (base == null) textContent = "true" }
    configuration.child("verify-signatures").textContent = signatures.toString()
    if (!useKeyServers) configuration.child("key-servers").setAttribute("enabled", "false")
    if (trustSources) {
      val trusted = configuration.child("trusted-artifacts")
      trusted.add("trust", "file" to ".*-sources[.]jar", "regex" to "true")
      trusted.add("trust", "file" to ".*-javadoc[.]jar", "regex" to "true")
      trusted.add("trust", "file" to "gradle-.*-src[.]zip", "regex" to "true")
    }

    val components = root.child("components")
    merge(lockfiles).forEach { (id, files) ->
      val component = components.add("component", "group" to id.group, "name" to id.name, "version" to id.version)
      files.forEach { file ->
        val artifact = component.add("artifact", "name" to file.name)
        val ignored = file.unknownPgp.associateWith { "Key could not be obtained" } +
          file.failedPgp.associateWith { "Signature did not match" }
        if (ignored.isNotEmpty()) {
          val keys = artifact.add("ignored-keys")
          ignored.toSortedMap().forEach { (key, reason) -> keys.add("ignored-key", "id" to key, "reason" to reason) }
        }
        file.pgp.sorted().forEach { artifact.add("pgp", "value" to it) }
        artifact.add("sha256", "value" to file.sha256, "origin" to ModuleLockfile.FILE_NAME)
      }
    }

    val out = java.io.StringWriter()
    TransformerFactory.newInstance().newTransformer().apply {
      setOutputProperty(OutputKeys.INDENT, "yes")
      setOutputProperty(OutputKeys.ENCODING, "UTF-8")
    }.transform(DOMSource(document), StreamResult(out))
    return out.toString()
  }

  /** Union of the files of all modules. The same file with two different checksums is never acceptable. */
  internal fun merge(lockfiles: Collection<ModuleLockfile>): Map<ModuleCoordinates, List<LockedFile>> {
    val merged = TreeMap<ModuleCoordinates, TreeMap<String, Pair<LockedFile, String>>>()
    lockfiles.forEach { lockfile ->
      lockfile.components.forEach { component ->
        val files = merged.getOrPut(component.id) { TreeMap() }
        component.files.forEach { file ->
          val (other, otherModule) = files[file.name] ?: (file to lockfile.module)
          if (other.sha256 != file.sha256) {
            throw InvalidModuleLockfileException(
              "Modules disagree about ${component.id} ${file.name}: $otherModule has sha256 ${other.sha256} " +
                "but ${lockfile.module} has ${file.sha256}",
            )
          }
          // A union would let one module extend which keys are trusted for all the others. One side may
          // lack keys that could not be obtained when it was generated.
          if (other.pgp.isNotEmpty() && file.pgp.isNotEmpty() && other.pgp != file.pgp) {
            throw InvalidModuleLockfileException(
              "Modules disagree about who signed ${component.id} ${file.name}: $otherModule has ${other.pgp.sorted()} " +
                "but ${lockfile.module} has ${file.pgp.sorted()}",
            )
          }
          val pgp = other.pgp + file.pgp
          files[file.name] = file.copy(
            pgp = pgp,
            unknownPgp = if (pgp.isEmpty()) other.unknownPgp + file.unknownPgp else other.unknownPgp intersect file.unknownPgp,
            failedPgp = other.failedPgp + file.failedPgp,
          ) to otherModule
        }
      }
    }
    return merged.mapValues { (_, files) -> files.values.map { it.first } }
  }
}
