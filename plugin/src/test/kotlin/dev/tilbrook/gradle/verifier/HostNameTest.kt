package dev.tilbrook.gradle.verifier

import dev.tilbrook.gradle.verifier.host.Host
import dev.tilbrook.gradle.verifier.host.HostArch
import dev.tilbrook.gradle.verifier.host.HostClassifiers
import dev.tilbrook.gradle.verifier.host.HostName
import dev.tilbrook.gradle.verifier.host.HostOs
import dev.tilbrook.gradle.verifier.model.ModuleCoordinates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostNameTest {
  private val linux = Host(HostOs.LINUX, HostArch.X86_64)
  private val linuxArm = Host(HostOs.LINUX, HostArch.AARCH64)
  private val mac = Host(HostOs.MACOS, HostArch.X86_64)
  private val macArm = Host(HostOs.MACOS, HostArch.AARCH64)
  private val windows = Host(HostOs.WINDOWS, HostArch.X86_64)

  private fun assertCounterpart(name: String, host: Host, expected: String) =
    assertTrue("$name on $host", expected in HostName.parse(name)!!.candidatesFor(host))

  @Test
  fun `finds the spelling publishers use`() {
    assertCounterpart("osx-aarch_64", linux, "linux-x86_64") // protoc, netty
    assertCounterpart("linux-x86_64", macArm, "osx-aarch_64")
    assertCounterpart("osx", linux, "linux") // aapt2
    assertCounterpart("osx", windows, "windows")
    assertCounterpart("mac-aarch64", linux, "linux") // JavaFX
    assertCounterpart("linux", macArm, "mac-aarch64")
    assertCounterpart("darwin-arm64", linux, "linux-x64") // Node.js
    assertCounterpart("darwin-arm64", windows, "win-x64")
    assertCounterpart("macos-aarch64", linux, "linux-x86_64") // Kotlin/Native
    assertCounterpart("natives-macos-arm64", linux, "natives-linux") // LWJGL
    assertCounterpart("skiko-awt-runtime-macos-arm64", linux, "skiko-awt-runtime-linux-x64")
    assertCounterpart("skiko-awt-runtime-macos-arm64", mac, "skiko-awt-runtime-macos-x64")
  }

  @Test
  fun `does not mistake Kotlin targets and ordinary words for hosts`() {
    listOf("okio-macosarm64", "okio-linuxx64", "okio-mingwx64", "machine", "winter", "kotlin-stdlib", "window-core")
      .forEach { assertNull(it, HostName.parse(it)) }
  }

  @Test
  fun `hosts of one library share a family`() {
    val names = listOf("skiko-awt-runtime-macos-arm64", "skiko-awt-runtime-linux-x64", "skiko-awt-runtime-linux-arm64")
    assertEquals(1, names.map { HostName.parse(it)!!.family }.distinct().size)
  }

  @Test
  fun `knows where a name runs`() {
    assertTrue(HostName.parse("osx")!!.runsOn(macArm))
    assertTrue(HostName.parse("osx")!!.runsOn(mac))
    assertTrue(!HostName.parse("osx-x86_64")!!.runsOn(macArm))
    assertTrue(!HostName.parse("linux")!!.runsOn(mac))
  }

  @Test
  fun `windows archives may be zips`() {
    val id = ModuleCoordinates("org.nodejs", "node", "24.0.0")
    val siblings = HostClassifiers.siblings(id, "node-24.0.0-darwin-arm64.tar.gz", listOf(linuxArm, windows))
    assertTrue(HostClassifiers.Sibling("linux-arm64", "tar.gz") in siblings)
    assertTrue(HostClassifiers.Sibling("win-x64", "zip") in siblings)
  }

  @Test
  fun `ordinary files have no siblings`() {
    val id = ModuleCoordinates("g", "lib", "1.0")
    listOf("lib-1.0.jar", "lib-1.0.pom", "lib-1.0-sources.jar", "lib-1.0.module").forEach {
      assertEquals(it, emptyList<Any>(), HostClassifiers.siblings(id, it, Host.all()))
    }
  }

  @Test
  fun `detects the current host`() {
    assertEquals("macos-aarch64", Host.current("Mac OS X", "aarch64").toString())
    assertEquals("linux-x86_64", Host.current("Linux", "amd64").toString())
    assertEquals("windows-x86_64", Host.current("Windows 11", "amd64").toString())
  }
}
