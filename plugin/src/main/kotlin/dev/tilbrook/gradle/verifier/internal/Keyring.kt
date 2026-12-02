package dev.tilbrook.gradle.verifier.internal

import org.gradle.api.GradleException
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.SortedMap
import java.util.TreeMap

/**
 * The keys that signed something, as an armored keyring.
 *
 * It contains nothing but the key material. User ids, self-signatures and subkeys that signed nothing
 * depend on which key server happened to answer, and Gradle uses none of them to verify a signature.
 */
internal class Keyring private constructor(private val keys: SortedMap<String, Key>) {
  constructor() : this(TreeMap())

  private class Key(val primary: ByteArray, val subkeys: SortedMap<String, ByteArray> = TreeMap())

  /** Both are encoded PGP packets. [subkey] is the one that signed, if it was not the primary key. */
  fun add(fingerprint: String, primary: ByteArray, subkey: ByteArray?) {
    val key = keys.getOrPut(fingerprint) { Key(packets(primary).single { it.tag == PUBLIC_KEY }.body) }
    subkey?.let(::packets)?.filter { it.tag == PUBLIC_SUBKEY }?.forEach { key.subkeys[hex(it.body)] = it.body }
  }

  fun isEmpty(): Boolean = keys.isEmpty()

  fun render(): String = keys.entries.joinToString("\n$SEPARATOR\n", postfix = "\n") { (fingerprint, key) ->
    val out = ByteArrayOutputStream()
    out.packet(PUBLIC_KEY, key.primary)
    key.subkeys.values.forEach { out.packet(PUBLIC_SUBKEY, it) }
    "$PUB$fingerprint\n" + armor(out.toByteArray())
  }

  private class Packet(val tag: Int, val body: ByteArray)

  companion object {
    private const val PUB = "pub "
    private const val SEPARATOR = "#----"
    private const val BEGIN = "-----BEGIN PGP PUBLIC KEY BLOCK-----"
    private const val END = "-----END PGP PUBLIC KEY BLOCK-----"
    private const val PUBLIC_KEY = 6
    private const val PUBLIC_SUBKEY = 14

    /** Reads [file], or nothing if there is none. */
    fun read(file: File): Keyring = try {
      if (file.isFile) parse(file.readText()) else Keyring()
    } catch (e: IllegalArgumentException) {
      throw GradleException("$file is damaged (${e.message}). Restore it, or delete it and generate again", e)
    }

    /** Reads what [render] wrote. Fails with an [IllegalArgumentException] if it is damaged. */
    fun parse(text: String): Keyring {
      val keyring = Keyring()
      text.split(SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() }.forEach { block ->
        val lines = block.lines()
        require(lines.first().startsWith(PUB) && BEGIN in lines && END in lines) { "not a key: ${lines.first()}" }
        val armored = lines.subList(lines.indexOf(BEGIN) + 1, lines.indexOf(END)).dropWhile { it.isNotEmpty() }.filter { it.isNotEmpty() }
        val bytes = Base64.getMimeDecoder().decode(armored.filterNot { it.startsWith("=") }.joinToString(""))
        val checksum = armored.lastOrNull { it.startsWith("=") }
        require(checksum == checksum(bytes)) { "wrong checksum in ${lines.first()}" }
        val packets = packets(bytes)
        val primary = packets.firstOrNull { it.tag == PUBLIC_KEY }
        requireNotNull(primary) { "no key in ${lines.first()}" }
        val key = Key(primary.body)
        packets.filter { it.tag == PUBLIC_SUBKEY }.forEach { key.subkeys[hex(it.body)] = it.body }
        keyring.keys[lines.first().removePrefix(PUB).trim()] = key
      }
      return keyring
    }

    /** RFC 4880, section 4.2. Partial and indeterminate lengths are not allowed for keys. */
    private fun packets(bytes: ByteArray): List<Packet> {
      val result = mutableListOf<Packet>()
      var at = 0
      fun next(): Int {
        require(at < bytes.size) { "truncated PGP data" }
        return bytes[at++].toInt() and 0xFF
      }
      fun number(size: Int): Int = (1..size).fold(0) { value, _ -> (value shl 8) or next() }
      while (at < bytes.size) {
        val header = next()
        require(header and 0x80 != 0) { "invalid PGP data" }
        val newFormat = header and 0x40 != 0
        val tag = if (newFormat) header and 0x3F else (header shr 2) and 0x0F
        val length = if (newFormat) {
          val first = next()
          when {
            first < 192 -> first
            first < 224 -> ((first - 192) shl 8) + next() + 192
            first == 255 -> number(4)
            else -> throw IllegalArgumentException("PGP packet with a partial length")
          }
        } else {
          require(header and 3 != 3) { "PGP packet with an indeterminate length" }
          number(1 shl (header and 3))
        }
        require(length >= 0 && length <= bytes.size - at) { "truncated PGP data" }
        result += Packet(tag, bytes.copyOfRange(at, at + length))
        at += length
      }
      return result
    }

    private fun ByteArrayOutputStream.packet(tag: Int, body: ByteArray) {
      write(0xC0 or tag)
      val size = body.size
      when {
        size < 192 -> write(size)
        size < 8384 -> {
          write(((size - 192) shr 8) + 192)
          write((size - 192) and 0xFF)
        }
        else -> {
          write(0xFF)
          listOf(24, 16, 8, 0).forEach { write((size shr it) and 0xFF) }
        }
      }
      write(body, 0, size)
    }

    private fun armor(bytes: ByteArray): String =
      listOf(BEGIN, "", Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(bytes), checksum(bytes), END).joinToString("\n")

    private fun checksum(bytes: ByteArray): String {
      var crc = 0xB704CE
      for (byte in bytes) {
        crc = crc xor ((byte.toInt() and 0xFF) shl 16)
        repeat(8) {
          crc = crc shl 1
          if (crc and 0x1000000 != 0) crc = crc xor 0x1864CFB
        }
      }
      crc = crc and 0xFFFFFF
      val encoded = byteArrayOf((crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte())
      return "=" + Base64.getEncoder().encodeToString(encoded)
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
  }
}
