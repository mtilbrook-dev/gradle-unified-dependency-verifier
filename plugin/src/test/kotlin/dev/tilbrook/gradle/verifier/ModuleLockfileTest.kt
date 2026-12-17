package dev.tilbrook.gradle.verifier

import dev.tilbrook.gradle.verifier.host.Host
import dev.tilbrook.gradle.verifier.model.ConfigurationUse
import dev.tilbrook.gradle.verifier.model.InvalidModuleLockfileException
import dev.tilbrook.gradle.verifier.model.LockedComponent
import dev.tilbrook.gradle.verifier.model.LockedFile
import dev.tilbrook.gradle.verifier.model.ModuleCoordinates
import dev.tilbrook.gradle.verifier.model.ModuleLockfile
import dev.tilbrook.gradle.verifier.model.Projections
import dev.tilbrook.gradle.verifier.model.RepositoryKeys
import dev.tilbrook.gradle.verifier.model.RepositoryPins
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URI

class ModuleLockfileTest {
  private val linux = Host.parse("linux-x86_64")
  private val mac = Host.parse("macos-aarch64")
  private val sha = "ab".repeat(32)
  private val key = "0123456789ABCDEF0123456789ABCDEF01234567"

  private fun lockfile(module: String = ":app", vararg components: LockedComponent) = ModuleLockfile(
    module, "java", setOf(linux, mac), setOf("compileClasspath", "runtimeClasspath", "testCompileClasspath"), components.toList(),
  )

  private val component = LockedComponent(
    id = ModuleCoordinates("g", "lib", "1.0"),
    direct = setOf(ConfigurationUse("compileClasspath")),
    transitive = setOf(ConfigurationUse("runtimeClasspath", setOf(linux))),
    tooling = setOf("tool"),
    repositories = setOf("https://repo.example/maven2", "https://odd.example/a,b c"),
    files = listOf(
      LockedFile("lib-1.0 odd%20name.jar", sha, setOf(key), setOf("0123456789ABCDEF"), setOf(key.reversed()), "linux-x86_64"),
    ),
  )

  @Test
  fun `survives a round trip`() {
    val original = lockfile(":app", component)
    assertEquals(original, ModuleLockfile.parse(original.render(), "test"))
    assertEquals(original.render(), ModuleLockfile.parse(original.render(), "test").render())
  }

  @Test
  fun `rejects anything it does not fully understand`() {
    val valid = lockfile(":app", component).render()
    fun assertInvalid(old: String, new: String) {
      assertTrue(old, old in valid)
      assertThrows(new, InvalidModuleLockfileException::class.java) { ModuleLockfile.parse(valid.replace(old, new), "test") }
    }
    assertInvalid("format=2", "format=3")
    assertInvalid("format=2", "format=1")
    assertInvalid("format=2\n", "")
    assertInvalid("module=:app\n", "")
    assertInvalid("direct=", "dierct=")
    assertInvalid("[g:lib:1.0]", "[g:lib]")
    assertInvalid("[g:lib:1.0]", "[g:lib:1.0")
    assertInvalid("sha256=$sha", "sha256=abc")
    assertInvalid(" sha256=$sha", "")
    assertInvalid("pgp=$key", "pgp=nonsense")
    assertInvalid("direct=compileClasspath", "direct=undeclaredClasspath")
    assertInvalid("@linux-x86_64", "@beos-ppc")
    assertInvalid("[g:lib:1.0]", "[g:lib:1.0]\n[g:lib:1.0]")
    assertInvalid("format=2", "<<<<<<< HEAD")
  }

  @Test
  fun `reads lockfiles of format 1, whose components are not pinned`() {
    val old = lockfile(":app", component.copy(repositories = emptySet())).render().replace("format=2", "format=1")
    assertEquals(lockfile(":app", component.copy(repositories = emptySet())), ModuleLockfile.parse(old, "test"))
  }

  @Test
  fun `components may only come from the repositories they are pinned to`() {
    fun component(version: String, vararg repositories: String) =
      LockedComponent(ModuleCoordinates("g", "lib", version), repositories = repositories.toSet())
    val pins = RepositoryPins.of(
      listOf(
        lockfile(":a", component("1.0", "https://a"), component("2.0", "https://b"), component("3.0")),
        lockfile(":b", component("1.0", "https://c"), LockedComponent(ModuleCoordinates("g", "other", "1.0"), repositories = setOf("https://a"))),
      ),
    )
    assertTrue(pins.allows("g", "lib", "1.0", "https://a"))
    assertTrue("modules are joined", pins.allows("g", "lib", "1.0", "https://c"))
    assertFalse(pins.allows("g", "lib", "1.0", "https://b"))
    assertFalse("a repository without a URL serves nothing pinned", pins.allows("g", "lib", "1.0", null))
    assertTrue("not pinned", pins.allows("g", "lib", "3.0", "https://elsewhere"))
    assertTrue("a module with an unpinned version is not pinned", pins.allows("g", "lib", "4.0", "https://elsewhere"))
    assertTrue(pins.allows("g", "other", null, "https://a"))
    assertFalse("version listings", pins.allows("g", "other", null, "https://b"))
    assertFalse("versions nobody locked", pins.allows("g", "other", "2.0", "https://b"))
    assertTrue("modules nobody locked", pins.allows("g", "new", "1.0", "https://b"))
    assertTrue(RepositoryPins.of(listOf(lockfile(":a", component("1.0")))).isEmpty)
  }

  @Test
  fun `repositories are named the same way on every machine`() {
    val root = File("/work/build")
    val home = File("/home/me")
    assertEquals("https://repo.example/maven2", RepositoryKeys.of(URI("https://repo.example/maven2/"), root, home))
    assertEquals("file:libs/repo", RepositoryKeys.of(File("/work/build/libs/repo").toURI(), root, home))
    assertEquals("file:.", RepositoryKeys.of(File("/work/build").toURI(), root, home))
    assertEquals("file:~/.m2/repository", RepositoryKeys.of(File("/home/me/.m2/repository").toURI(), root, home))
    // Elsewhere the URL stays absolute, with a drive on Windows.
    val elsewhere = File("/opt/repo").toURI()
    assertEquals(elsewhere.toString().trimEnd('/'), RepositoryKeys.of(elsewhere, root, home))
    assertEquals(null, RepositoryKeys.of(null, root, home))
  }

  @Test
  fun `native lock state only has what resolves on the host`() {
    val lockfile = lockfile(":app", component)
    assertEquals("g:lib:1.0=compileClasspath,runtimeClasspath", Projections.gradleLockfile(lockfile, linux).lines()[1])
    assertEquals("g:lib:1.0=compileClasspath", Projections.gradleLockfile(lockfile, mac).lines()[1])
    assertTrue("empty=runtimeClasspath,testCompileClasspath" in Projections.gradleLockfile(lockfile, mac).lines())
  }

  @Test
  fun `merged lockfile qualifies configurations and covers every host`() {
    val merged = Projections.mergedLockfile(listOf(lockfile(":", component), lockfile(":app", component)))
    assertTrue(
      "g:lib:1.0=:app:compileClasspath,:app:runtimeClasspath,:compileClasspath,:runtimeClasspath" in merged.lines(),
    )
    assertTrue("empty=:app:testCompileClasspath,:testCompileClasspath" in merged.lines())
  }

  @Test
  fun `merged lockfile sorts by group then module with every version adjacent`() {
    val ids = listOf(
      "com.foo-bar:x:1.0", "com.foo:core-jvm:1.0", "com.foo:core:1.9", "org.a2:x:1", "com.foo:core:1.0", "org.a:x:1",
    )
    val components = ids.map { LockedComponent(ModuleCoordinates.parse(it), direct = setOf(ConfigurationUse("compileClasspath"))) }
    val merged = Projections.mergedLockfile(listOf(lockfile(":app", *components.toTypedArray())))
    assertEquals(
      listOf("com.foo:core:1.0", "com.foo:core:1.9", "com.foo:core-jvm:1.0", "com.foo-bar:x:1.0", "org.a:x:1", "org.a2:x:1"),
      merged.lines().filter { '=' in it && !it.startsWith("empty=") }.map { it.substringBefore('=') },
    )
  }

  @Test
  fun `modules must agree on checksums`() {
    val other = component.copy(files = component.files.map { it.copy(sha256 = "cd".repeat(32)) })
    assertThrows(InvalidModuleLockfileException::class.java) {
      Projections.merge(listOf(lockfile(":a", component), lockfile(":b", other)))
    }
  }

  @Test
  fun `modules must agree on signers`() {
    val other = component.copy(files = component.files.map { it.copy(pgp = setOf("F".repeat(40))) })
    assertThrows(InvalidModuleLockfileException::class.java) {
      Projections.merge(listOf(lockfile(":a", component), lockfile(":b", other)))
    }
  }

  @Test
  fun `sources are only trusted when asked to`() {
    fun metadata(trust: Boolean) = Projections.verificationMetadata(listOf(lockfile(":app", component)), true, false, trust, null)
    assertTrue("sources" in metadata(true))
    assertFalse("sources" in metadata(false))
    assertTrue("enabled=\"false\"" in metadata(false))
  }

  @Test
  fun `recognises the generate task and its abbreviations`() {
    listOf("generateModuleLockfile", ":app:generateModuleLockfile", "gML", "genModLock", ":a:gModL")
      .forEach { assertTrue(it, VerifierOptions.isGenerateTask(it)) }
    listOf("build", "generate", "generateSources", "g", "mergeModuleLockfiles", "configureModuleLockValidation", "generateModuleLockfileX")
      .forEach { assertFalse(it, VerifierOptions.isGenerateTask(it)) }
  }
}
