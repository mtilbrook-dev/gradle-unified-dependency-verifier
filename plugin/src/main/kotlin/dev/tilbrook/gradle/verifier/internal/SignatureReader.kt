package dev.tilbrook.gradle.verifier.internal

import org.gradle.api.GradleException
import org.gradle.api.internal.artifacts.verification.signatures.BuildTreeDefinedKeys
import org.gradle.api.internal.artifacts.verification.signatures.SignatureVerificationResultBuilder
import org.gradle.api.internal.artifacts.verification.signatures.SignatureVerificationServiceFactory
import org.gradle.internal.concurrent.Stoppable
import org.gradle.internal.service.ServiceRegistry
import org.gradle.security.internal.PublicKeyResultBuilder
import java.io.File
import java.lang.reflect.Proxy
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Checks signatures with the service Gradle uses for verification, so key lookup, caching and the
 * project's `verification-keyring` behave identically when generating and when verifying.
 *
 * Gradle's callbacks mention Bouncy Castle types that plugins cannot link against, hence the proxies.
 */
internal class SignatureReader(services: ServiceRegistry, keyringDir: File, keyServers: List<String>) : Stoppable {

  class Result(val verified: Set<String>, val unknown: Set<String>, val failed: Set<String>)

  private val service = services.get(SignatureVerificationServiceFactory::class.java).create(
    BuildTreeDefinedKeys(keyringDir, null),
    keyServers.map(URI::create),
    keyServers.isNotEmpty(),
  )

  /** Every verified key, by fingerprint. Subkeys are exported through the ring that contains them. */
  private val verifiedKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

  /** Keys that could not be obtained, and files whose signature is wrong. */
  val unknownKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()
  val failedFiles: MutableSet<String> = ConcurrentHashMap.newKeySet()

  fun read(file: File, signature: File): Result {
    val verified = sortedSetOf<String>()
    val unknown = sortedSetOf<String>()
    val failed = sortedSetOf<String>()
    val callback = proxy<SignatureVerificationResultBuilder> { method, args ->
      when (method) {
        "verified" -> verified += fingerprint(args[0])
        "missingKey" -> unknown += (args[0] as String).uppercase()
        "failed" -> failed += fingerprint(args[0])
      }
    }
    service.verify(file, signature, emptySet(), emptySet(), callback)
    verifiedKeys += verified
    unknownKeys += unknown
    if (failed.isNotEmpty()) failedFiles += file.name
    return Result(verified, unknown, failed)
  }

  /** Adds the keys seen in this build to the armored keyring at [file], keeping the ones already there. */
  @Synchronized
  fun exportKeyring(file: File) {
    val keyring = try {
      if (file.isFile) Keyring.parse(file.readText()) else Keyring()
    } catch (e: IllegalArgumentException) {
      throw GradleException("$file is damaged (${e.message}). Restore it, or delete it and generate again", e)
    }
    verifiedKeys.forEach { fingerprint ->
      val callback = proxy<PublicKeyResultBuilder> { method, args ->
        if (method == "keyRing") {
          val ring = args[0]
          val primary = ring.javaClass.getMethod("getPublicKey").invoke(ring)
          val signer = ring.javaClass.getMethod("getPublicKey", ByteArray::class.java).invoke(ring, fingerprint.hexToBytes())
          keyring.add(
            fingerprint(primary),
            encodePacket(primary),
            signer?.takeIf { fingerprint(it) != fingerprint(primary) }?.let(::encodePacket),
          )
        }
      }
      service.publicKeyService.findByFingerprint(fingerprint.hexToBytes(), callback)
    }
    if (keyring.isEmpty()) return
    val content = keyring.render()
    if (!file.isFile || file.readText() != content) {
      file.parentFile.mkdirs()
      file.writeText(content)
    }
  }

  override fun stop() = service.stop()

  private fun fingerprint(key: Any): String =
    (key.javaClass.getMethod("getFingerprint").invoke(key) as ByteArray).joinToString("") { "%02X".format(it) }

  private fun encodePacket(key: Any): ByteArray {
    val packet = key.javaClass.getMethod("getPublicKeyPacket").invoke(key)
    return packet.javaClass.getMethod("getEncoded").invoke(packet) as ByteArray
  }

  private fun String.hexToBytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

  private inline fun <reified T : Any> proxy(crossinline handler: (method: String, args: Array<Any>) -> Unit): T =
    T::class.java.cast(
      Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, method, args ->
        when (method.name) {
          "toString" -> "proxy"
          "hashCode" -> System.identityHashCode(self)
          "equals" -> self === args?.get(0)
          else -> {
            @Suppress("UNCHECKED_CAST")
            handler(method.name, (args ?: emptyArray<Any>()) as Array<Any>)
            null
          }
        }
      },
    )
}
