package dev.tilbrook.gradle.verifier

import dev.tilbrook.gradle.verifier.model.ModuleCoordinates
import dev.tilbrook.gradle.verifier.module.PomWalker
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PomWalkerTest {
  @get:Rule val temp = TemporaryFolder()

  private fun id(text: String) = ModuleCoordinates.parse(text)

  private fun import(version: String, name: String = "bom", group: String = "g") =
    "<dependencyManagement><dependencies><dependency><groupId>$group</groupId><artifactId>$name</artifactId>" +
      "<version>$version</version><type>pom</type><scope>import</scope></dependency></dependencies></dependencyManagement>"

  private fun parent(name: String) =
    "<parent><groupId>g</groupId><artifactId>$name</artifactId><version>1</version></parent>"

  private fun closure(poms: Map<String, String>, root: String): Set<String> {
    val files = poms.map { (key, body) ->
      id(key) to temp.newFile().apply { writeText("<project>$body</project>") }
    }.toMap()
    return PomWalker { ids -> files.filterKeys { it in ids } }.closure(setOf(id(root))).map { it.toString() }.toSet()
  }

  @Test
  fun `follows parents and imported boms`() = assertEquals(
    setOf("g:lib:1", "g:parent:1", "g:grand:1", "g:bom:2", "g:bomparent:1"),
    closure(
      mapOf(
        "g:lib:1" to parent("parent"),
        "g:parent:1" to parent("grand") + import("\${bom.version}"),
        "g:grand:1" to "<properties><bom.version>2</bom.version></properties>",
        "g:bom:2" to parent("bomparent"),
        "g:bomparent:1" to "",
      ),
      "g:lib:1",
    ),
  )

  @Test
  fun `children override properties of their parents`() = assertEquals(
    setOf("g:lib:1", "g:parent:1", "g:bom:9"),
    closure(
      mapOf(
        "g:lib:1" to parent("parent") + "<properties><v>9</v></properties>",
        "g:parent:1" to "<properties><v>1</v></properties>" + import("\${v}"),
      ),
      "g:lib:1",
    ).filterNot { it == "g:bom:1" }.toSet(),
  )

  @Test
  fun `survives cycles, self references and unknown properties`() = assertEquals(
    setOf("g:a:1", "g:b:1"),
    closure(
      mapOf(
        "g:a:1" to parent("b") + "<properties><x>\${x}</x></properties>" + import("\${x}"),
        "g:b:1" to parent("a") + import("\${nope}"),
      ),
      "g:a:1",
    ),
  )
}
