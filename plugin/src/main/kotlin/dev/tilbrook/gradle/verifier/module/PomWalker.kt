package dev.tilbrook.gradle.verifier.module

import dev.tilbrook.gradle.verifier.model.ModuleCoordinates
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Finds the parents and imported BOMs of a POM. Gradle caches the parsed result of a POM without
 * them, so on a machine with a warm cache they are never read, while a clean machine verifies them.
 */
internal class PomWalker(private val fetch: (Set<ModuleCoordinates>) -> Map<ModuleCoordinates, File>) {
  private class Pom(val parent: ModuleCoordinates?, val properties: Map<String, String>, val imports: List<Triple<String, String, String>>)

  private val poms = HashMap<ModuleCoordinates, Pom?>()

  /** Every POM reachable from [roots], including the roots. */
  fun closure(roots: Set<ModuleCoordinates>): Set<ModuleCoordinates> {
    val seen = LinkedHashSet<ModuleCoordinates>()
    var pending = roots
    while (pending.isNotEmpty()) {
      seen += pending
      load(pending)
      // Imports can use properties of any ancestor, so parents come first.
      val parents = pending.mapNotNullTo(LinkedHashSet()) { poms[it]?.parent } - seen
      pending = if (parents.isNotEmpty()) parents else seen.flatMapTo(LinkedHashSet(), ::importsOf) - seen
    }
    return seen
  }

  private fun load(ids: Set<ModuleCoordinates>) {
    val missing = ids.filterTo(LinkedHashSet()) { it !in poms }
    if (missing.isEmpty()) return
    val files = fetch(missing)
    missing.forEach { id -> poms[id] = files[id]?.let { parse(it) } }
  }

  private fun importsOf(id: ModuleCoordinates): List<ModuleCoordinates> {
    val lineage = generateSequence(id) { poms[it]?.parent }.take(MAX_DEPTH).toList()
    // Nearest definition wins, as in Maven.
    val properties = HashMap<String, String>()
    lineage.reversed().forEach { properties += poms[it]?.properties.orEmpty() }
    properties["project.version"] = id.version
    properties["project.groupId"] = id.group
    properties["pom.version"] = id.version
    properties["version"] = id.version
    poms[id]?.parent?.let {
      properties["project.parent.version"] = it.version
      properties["project.parent.groupId"] = it.group
    }
    return lineage.flatMap { poms[it]?.imports.orEmpty() }.mapNotNull { (group, name, version) ->
      val resolved = listOf(group, name, version).map { interpolate(it, properties) }
      resolved.takeIf { parts -> parts.none { it == null } }?.let { ModuleCoordinates(it[0]!!, it[1]!!, it[2]!!) }
    }
  }

  private fun interpolate(text: String, properties: Map<String, String>): String? {
    var current = text
    repeat(MAX_DEPTH) {
      if ("\${" !in current) return current.takeIf { it.isNotEmpty() }
      // An unknown property is left in place, and the remaining placeholder ends in null below.
      current = PLACEHOLDER.replace(current) { properties[it.groupValues[1]] ?: it.value }
    }
    return null
  }

  private fun parse(file: File): Pom? = try {
    val factory = DocumentBuilderFactory.newInstance().apply {
      setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
      setFeature("http://xml.org/sax/features/external-general-entities", false)
      setFeature("http://xml.org/sax/features/external-parameter-entities", false)
      isXIncludeAware = false
      isExpandEntityReferences = false
    }
    val builder = factory.newDocumentBuilder().apply { setErrorHandler(null) }
    val project = builder.parse(file).documentElement
    val parent = project.child("parent")
    Pom(
      parent = parent?.let {
        val (group, name, version) = listOf("groupId", "artifactId", "version").map { tag -> it.text(tag) }
        if (group == null || name == null || version == null) null else ModuleCoordinates(group, name, version)
      },
      properties = project.child("properties")?.children().orEmpty().associate { it.tagName to it.textContent.trim() },
      imports = project.child("dependencyManagement")?.child("dependencies")?.children().orEmpty()
        .filter { it.text("scope") == "import" }
        .map { Triple(it.text("groupId").orEmpty(), it.text("artifactId").orEmpty(), it.text("version").orEmpty()) },
    )
  } catch (e: org.xml.sax.SAXException) {
    null
  }

  private fun Element.children(): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

  private fun Element.child(tag: String): Element? = children().firstOrNull { it.tagName == tag }

  private fun Element.text(tag: String): String? = child(tag)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

  private companion object {
    const val MAX_DEPTH = 32
    val PLACEHOLDER = Regex("\\$\\{([^}]+)}")
  }
}
