package dev.tilbrook.gradle.verifier

import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags
import org.bouncycastle.openpgp.PGPKeyPair
import org.bouncycastle.openpgp.PGPKeyRingGenerator
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureGenerator
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyPair
import org.bouncycastle.openpgp.operator.bc.BcPGPDigestCalculatorProvider
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Date
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A Maven repository on disk whose files are signed with keys made for the test. */
class TestRepository(val root: File) {
  /** Signs with its primary key, or with a subkey like most publishers when [subkey] is set. */
  class Key(subkey: Boolean = false) {
    private val primary = newPair()
    private val unusedSubkey = newPair()
    private val pair: PGPKeyPair = if (subkey) newPair() else primary
    val fingerprint: String = hex(pair)
    val primaryFingerprint: String = hex(primary)
    val longId: String = "%016X".format(pair.keyID)

    private fun newPair(): PGPKeyPair = BcPGPKeyPair(
      PublicKeyAlgorithmTags.RSA_GENERAL,
      RSAKeyPairGenerator().apply {
        init(RSAKeyGenerationParameters(BigInteger.valueOf(65537), SecureRandom(), 2048, 12))
      }.generateKeyPair(),
      Date(),
    )

    private fun hex(pair: PGPKeyPair) = pair.publicKey.fingerprint.joinToString("") { "%02X".format(it) }

    /** Key servers differ in which user ids, signatures and other subkeys they hand out. */
    fun armoredPublicKey(userId: String = "test <test@example.com>", withUnusedSubkey: Boolean = false): String {
      val ring = PGPKeyRingGenerator(
        PGPSignature.POSITIVE_CERTIFICATION, primary, userId,
        BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA1), null, null, signer(), null,
      ).apply {
        if (withUnusedSubkey) addSubKey(unusedSubkey)
        if (pair !== primary) addSubKey(pair)
      }.generatePublicKeyRing()
      return armor(ring.encoded)
    }

    fun sign(content: ByteArray): String {
      val generator = PGPSignatureGenerator(signer(), pair.publicKey)
      generator.init(PGPSignature.BINARY_DOCUMENT, pair.privateKey)
      generator.update(content)
      return armor(generator.generate().encoded)
    }

    private fun signer() = BcPGPContentSignerBuilder(pair.publicKey.algorithm, HashAlgorithmTags.SHA256)

    private fun armor(bytes: ByteArray) = ByteArrayOutputStream().also { out ->
      ArmoredOutputStream.builder().clearHeaders().build(out).use { it.write(bytes) }
    }.toString()
  }

  var key: Key? = null

  private fun dir(group: String, name: String, version: String) =
    root.resolve("${group.replace('.', '/')}/$name/$version").apply { mkdirs() }

  fun file(group: String, name: String, version: String, suffix: String) =
    dir(group, name, version).resolve("$name-$version$suffix")

  fun put(target: File, content: ByteArray) {
    target.writeBytes(content)
    key?.let { target.resolveSibling("${target.name}.asc").writeText(it.sign(content)) }
  }

  /** Publishes a module. Dependencies are `group:name:version`, optionally prefixed with `runtime `. */
  fun module(
    notation: String,
    dependencies: List<String> = emptyList(),
    parent: String? = null,
    packaging: String = "jar",
    classifiers: List<String> = emptyList(),
    extra: String = "",
  ) {
    val (group, name, version) = notation.split(':')
    val parentXml = parent?.split(':')?.let { (g, n, v) ->
      "<parent><groupId>$g</groupId><artifactId>$n</artifactId><version>$v</version><relativePath/></parent>"
    }.orEmpty()
    val dependencyXml = dependencies.joinToString("") {
      val (g, n, v) = it.removePrefix("runtime ").split(':')
      val scope = if (it.startsWith("runtime ")) "runtime" else "compile"
      "<dependency><groupId>$g</groupId><artifactId>$n</artifactId><version>$v</version><scope>$scope</scope></dependency>"
    }
    val pom = "<project><modelVersion>4.0.0</modelVersion>$parentXml<groupId>$group</groupId><artifactId>$name</artifactId>" +
      "<version>$version</version><packaging>$packaging</packaging>$extra<dependencies>$dependencyXml</dependencies></project>"
    put(file(group, name, version, ".pom"), pom.toByteArray())
    if (packaging == "jar") put(file(group, name, version, ".jar"), jar(notation))
    classifiers.forEach { put(file(group, name, version, "-$it.jar"), jar("$notation:$it")) }
  }

  fun jar(content: String): ByteArray = ByteArrayOutputStream().also { out ->
    ZipOutputStream(out).use { zip ->
      zip.putNextEntry(ZipEntry("content.txt").apply { time = 0 })
      zip.write(content.toByteArray())
    }
  }.toByteArray()

  companion object {
    fun sha256(file: File): String =
      MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
  }
}
