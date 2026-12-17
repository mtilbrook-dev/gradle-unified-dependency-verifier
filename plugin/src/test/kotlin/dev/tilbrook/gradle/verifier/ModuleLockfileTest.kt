package dev.tilbrook.gradle.verifier

import dev.tilbrook.gradle.verifier.host.Host
import dev.tilbrook.gradle.verifier.model.ConfigurationUse
import dev.tilbrook.gradle.verifier.model.InvalidModuleLockfileException
import dev.tilbrook.gradle.verifier.model.LockedComponent
import dev.tilbrook.gradle.verifier.model.LockedFile
import dev.tilbrook.gradle.verifier.model.ModuleCoordinates
import dev.tilbrook.gradle.verifier.model.ModuleLockfile
import dev.tilbrook.gradle.verifier.model.Projections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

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
    assertInvalid("format=1", "format=2")
    assertInvalid("format=1\n", "")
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
    assertInvalid("format=1", "<<<<<<< HEAD")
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
