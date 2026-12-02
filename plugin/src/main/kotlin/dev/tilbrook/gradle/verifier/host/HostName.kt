package dev.tilbrook.gradle.verifier.host

/**
 * A module name or classifier that embeds an operating system, for example `osx-aarch_64`,
 * `skiko-awt-runtime-macos-arm64` or `natives-linux`.
 *
 * Tokens only match on separator boundaries, so Kotlin target suffixes such as `okio-macosarm64`
 * are not mistaken for host binaries.
 */
internal class HostName private constructor(
  private val text: String,
  private val osRange: IntRange,
  private val archRange: IntRange?,
  val os: HostOs,
  val arch: HostArch?,
) {
  /** The name with the host removed. Names of one library for different hosts share a family. */
  val family: String
    get() = replace("{os}", if (archRange == null) null else "{arch}").replace(Regex("[-_.]?\\{arch}"), "")

  fun runsOn(host: Host): Boolean = host.os == os && (arch == null || arch == host.arch)

  /** Spellings of this name for [host], most likely first. Publishers do not agree on one spelling. */
  fun candidatesFor(host: Host): List<String> {
    val osNames = if (host.os == os) listOf(text.substring(osRange)) else host.os.aliases
    val archNames: List<String?> = when {
      archRange == null -> listOf(null)
      host.arch == arch -> listOf(text.substring(archRange)) + host.arch.aliases + null
      else -> host.arch.aliases + null
    }
    val names = osNames.flatMap { osName -> archNames.map { replace(osName, it) } }.toMutableList()
    if (archRange == null) {
      // JavaFX style: `linux` is x86_64 and `linux-aarch64` is the arm build.
      names += osNames.flatMap { osName -> host.arch.aliases.map { insertArch(osName, it) } }
    }
    return names.distinct().filter { it.isNotEmpty() }
  }

  private fun insertArch(osName: String, archName: String): String =
    text.replaceRange(osRange, "$osName-$archName")

  private fun replace(osName: String, archName: String?): String {
    val edits = buildList {
      add(osRange to osName)
      if (archRange != null) {
        if (archName != null) {
          add(archRange to archName)
        } else {
          // Drop the separator along with the architecture.
          val start = if (archRange.first > 0) archRange.first - 1 else archRange.first
          val end = if (archRange.first > 0) archRange.last else minOf(archRange.last + 1, text.lastIndex)
          add(start..end to "")
        }
      }
    }
    return edits.sortedByDescending { it.first.first }.fold(text) { acc, (range, value) -> acc.replaceRange(range, value) }
  }

  companion object {
    private val osByAlias = HostOs.values().flatMap { os -> os.aliases.map { it to os } }.toMap()
    private val archByAlias = HostArch.values().flatMap { arch -> arch.aliases.map { it to arch } }.toMap()

    private fun tokens(aliases: Set<String>) = Regex(
      "(?<![A-Za-z0-9])(" + aliases.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) } + ")(?![A-Za-z0-9])",
    )

    private val osPattern = tokens(osByAlias.keys)
    private val archPattern = tokens(archByAlias.keys)

    fun parse(text: String): HostName? {
      val os = osPattern.findAll(text).lastOrNull() ?: return null
      val arch = archPattern.findAll(text).firstOrNull { it.range.first > os.range.last }
        ?: archPattern.findAll(text).lastOrNull { it.range.last < os.range.first }
      return HostName(
        text = text,
        osRange = os.range,
        archRange = arch?.range,
        os = osByAlias.getValue(os.value),
        arch = arch?.let { archByAlias.getValue(it.value) },
      )
    }
  }
}
