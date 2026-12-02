package dev.tilbrook.gradle.verifier.host

import java.io.Serializable

enum class HostOs(val id: String, internal val aliases: List<String>) {
  LINUX("linux", listOf("linux")),
  MACOS("macos", listOf("macos", "osx", "macosx", "mac", "darwin")),
  WINDOWS("windows", listOf("windows", "win", "win32", "mingw")),
}

enum class HostArch(val id: String, internal val aliases: List<String>) {
  X86_64("x86_64", listOf("x86_64", "x86-64", "x64", "amd64")),
  AARCH64("aarch64", listOf("aarch64", "aarch_64", "arm64", "arm8")),
}

/** A machine a build can run on. Serialised as `os-arch`, for example `linux-x86_64`. */
data class Host(val os: HostOs, val arch: HostArch) : Comparable<Host>, Serializable {
  override fun compareTo(other: Host): Int = toString().compareTo(other.toString())

  override fun toString(): String = "${os.id}-${arch.id}"

  companion object {
    fun parse(text: String): Host =
      all().firstOrNull { it.toString() == text }
        ?: throw IllegalArgumentException("Unknown host '$text', expected one of ${all().joinToString()}")

    fun all(): List<Host> = HostOs.values().flatMap { os -> HostArch.values().map { Host(os, it) } }

    fun current(
      osName: String = System.getProperty("os.name"),
      osArch: String = System.getProperty("os.arch"),
    ): Host {
      val os = when {
        osName.startsWith("Mac", ignoreCase = true) || osName.startsWith("Darwin", ignoreCase = true) -> HostOs.MACOS
        osName.startsWith("Windows", ignoreCase = true) -> HostOs.WINDOWS
        else -> HostOs.LINUX
      }
      val arch = if (osArch in HostArch.AARCH64.aliases) HostArch.AARCH64 else HostArch.X86_64
      return Host(os, arch)
    }
  }
}
