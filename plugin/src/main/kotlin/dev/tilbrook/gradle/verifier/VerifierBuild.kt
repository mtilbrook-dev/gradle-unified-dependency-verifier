package dev.tilbrook.gradle.verifier

import dev.tilbrook.gradle.verifier.model.InvalidModuleLockfileException
import dev.tilbrook.gradle.verifier.model.ModuleLockfile
import dev.tilbrook.gradle.verifier.model.Projections
import java.io.File
import java.io.Serializable
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Where the files of one build live. Serialisable because isolated project actions carry it. */
data class VerifierLayout(val rootDir: File, val cacheDir: File) : Serializable {
  val workDir: File get() = cacheDir.resolve("unified-dependency-verifier")

  /** Plays the role of the `gradle` directory for Gradle's verifier. */
  val verificationDir: File get() = workDir.resolve("gradle")
  val projectGradleDir: File get() = rootDir.resolve("gradle")
  val keyring: File get() = projectGradleDir.resolve("module-lock.keys")

  fun moduleLockfile(projectDir: File): File = projectDir.resolve(ModuleLockfile.FILE_NAME)

  fun gradleLockfile(projectPath: String): File =
    workDir.resolve("locks").resolve(if (projectPath == ":") "root" else projectPath.removePrefix(":").replace(':', '/'))
      .resolve("gradle.lockfile")
}

/**
 * Turns module lockfiles into the files Gradle reads. They are written without looking at what is there,
 * because looking would make the derived files an input of the configuration cache.
 */
internal class LockProjector(private val options: VerifierOptions, private val layout: VerifierLayout) {

  fun projectLocking(projectPath: String, lockfile: ModuleLockfile?) {
    val target = layout.gradleLockfile(projectPath)
    if (lockfile == null) target.delete() else target.replaceWith(Projections.gradleLockfile(lockfile, options.currentHost))
  }

  fun projectVerification(lockfiles: Collection<ModuleLockfile>, ideSync: Boolean) {
    val base = layout.projectGradleDir.resolve("verification-metadata.xml").takeIf(File::isFile)
    val hasKeyring = layout.keyring.isFile
    layout.verificationDir.resolve("verification-metadata.xml").replaceWith(
      Projections.verificationMetadata(
        lockfiles = lockfiles,
        signatures = options.signatures,
        // Every key the lockfiles mention is in the keyring, so the network adds nothing but flakiness.
        useKeyServers = base != null || !hasKeyring,
        trustSources = ideSync,
        base = base,
      ),
    )
    projectKeyring(layout.verificationDir)
  }

  /**
   * Gradle reads one keyring, by name, from [dir]. It gets the keys of the lockfiles and the project's own armored
   * keyring, so that generating knows the same keys as verifying.
   */
  fun projectKeyring(dir: File) {
    val keyring = dir.resolve("verification-keyring.keys")
    val rings = listOf(layout.keyring, layout.projectGradleDir.resolve("verification-keyring.keys")).filter(File::isFile)
    if (rings.isEmpty()) keyring.delete() else keyring.replaceWith(rings.joinToString("\n") { it.readText() })
  }

  private fun File.replaceWith(content: String) {
    parentFile.mkdirs()
    // Atomic because an IDE and a terminal can configure the same build at once.
    val temporary = File.createTempFile(name, null, parentFile)
    temporary.writeText(content)
    Files.move(temporary.toPath(), toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
  }
}

internal fun parseModuleLockfile(text: String, file: File, projectPath: String): ModuleLockfile {
  val lockfile = ModuleLockfile.parse(text, file.path)
  if (lockfile.module != projectPath) {
    throw InvalidModuleLockfileException("${file.path}: belongs to module ${lockfile.module}, not $projectPath")
  }
  return lockfile
}
