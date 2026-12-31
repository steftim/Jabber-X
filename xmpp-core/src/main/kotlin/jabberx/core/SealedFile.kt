package jabberx.core

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.File
import java.io.IOException
import java.security.SecureRandom

/** Зашифрований файл (XEP-0454): ключ лежить у самому посиланні після «#», сервер його не бачить. */
class SealedFile(val url: String, private val iv: ByteArray, private val key: ByteArray) {
  /** Посилання, яке передається всередині зашифрованого повідомлення. */
  val link get() = "aesgcm://" + url.removePrefix("https://") + "#" + (iv + key).joinToString("") { "%02x".format(it) }

  fun attachment(): Attachment {
    val name = Media.nameOf(url)
    return Attachment(link, name, SyncFunctions.mimeType(name), 0, 0, 0, 0)
  }

  fun at(url: String) = SealedFile(url, iv, key)

  /** Не тримає файл у пам'яті цілком. Розшифроване можна використовувати лише після успішного завершення: справжність перевіряється в кінці. */
  private fun run(isSealing: Boolean, from: File, to: File, check: () -> Unit) {
    val gcm = GCMBlockCipher.newInstance(AESEngine.newInstance())
    gcm.init(isSealing, AEADParameters(KeyParameter(key), TAG * 8, iv))
    val input = ByteArray(64 * 1024)
    val output = ByteArray(gcm.getUpdateOutputSize(input.size) + 2 * TAG)
    from.inputStream().use { source ->
      to.outputStream().use { target ->
        while (true) {
          check()
          val n = source.read(input)
          if (n < 0) break
          target.write(output, 0, gcm.processBytes(input, 0, n, output, 0))
        }
        val n = try { gcm.doFinal(output, 0) } catch (e: InvalidCipherTextException) { throw IOException("The file is damaged", e) }
        target.write(output, 0, n)
      }
    }
  }

  fun seal(from: File, to: File, check: () -> Unit = {}) = run(true, from, to, check)
  fun open(from: File, to: File, check: () -> Unit = {}) = run(false, from, to, check)

  companion object {
    const val TAG = 16
    private const val SCHEME = "aesgcm://"

    fun isLink(url: String) = url.startsWith(SCHEME, true)

    fun create() = SecureRandom().let { r -> SealedFile("", ByteArray(12).also(r::nextBytes), ByteArray(32).also(r::nextBytes)) }

    /** null, якщо це не посилання на зашифрований файл. */
    fun parse(text: String): SealedFile? {
      if (!isLink(text) || text.any(Char::isWhitespace)) return null
      val secret = text.substringAfterLast('#', "")
      // Давні клієнти брали 16 байтів початкового вектора
      if (secret.length != 88 && secret.length != 96) return null
      val bytes = try { secret.chunked(2).map { it.toInt(16).toByte() }.toByteArray() } catch (_: NumberFormatException) { return null }
      val split = bytes.size - 32
      return SealedFile("https://" + text.substring(SCHEME.length).substringBeforeLast('#'), bytes.copyOf(split), bytes.copyOfRange(split, bytes.size))
    }
  }
}
