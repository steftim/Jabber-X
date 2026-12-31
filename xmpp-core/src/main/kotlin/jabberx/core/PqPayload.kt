package jabberx.core

import org.bouncycastle.crypto.digests.SHA3Digest
import org.bouncycastle.crypto.macs.KMAC
import org.bouncycastle.crypto.params.KeyParameter
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Шифрування самого вмісту в PQ-OMEMO2: розділи 5.4 і 5.5 специфікації monocles. */
internal object PqPayload {
  const val KEY = 32
  private const val IV = 12

  /** Прив'язує шифр до того, хто, кому й з якого пристрою його надіслав. */
  fun binding(from: String, to: String, device: Int): ByteArray =
    "OMEMO2\u0000$from\u0000$to\u0000".toByteArray() + ByteBuffer.allocate(4).putInt(device).array()

  private fun kmac(key: ByteArray, binding: ByteArray, label: String, size: Int) = ByteArray(size).also { out ->
    val mac = KMAC(256, label.toByteArray())
    mac.init(KeyParameter(key))
    mac.update(binding, 0, binding.size)
    mac.doFinal(out, 0, size)
  }

  /** 32 байти ключа, за ними 12 байтів початкового вектора. */
  fun derive(key: ByteArray, binding: ByteArray) = kmac(key, binding, "monocles:omemo2:payload:v3", KEY + IV)
  /** Не дає надіслати різним пристроям різні ключі до того самого шифру. */
  fun commit(key: ByteArray, binding: ByteArray) = kmac(key, binding, "monocles:omemo2:key-commitment:v3", 64)

  private fun gcm(mode: Int, key: ByteArray, binding: ByteArray, data: ByteArray): ByteArray {
    val derived = derive(key, binding)
    return Cipher.getInstance("AES/GCM/NoPadding").run {
      init(mode, SecretKeySpec(derived, 0, KEY, "AES"), GCMParameterSpec(128, derived, KEY, IV))
      updateAAD(binding)
      doFinal(data)
    }
  }

  fun seal(key: ByteArray, binding: ByteArray, text: ByteArray) = gcm(Cipher.ENCRYPT_MODE, key, binding, text)

  fun open(key: ByteArray, binding: ByteArray, payload: ByteArray, commit: ByteArray?): ByteArray {
    if (key.size != KEY || commit == null || !MessageDigest.isEqual(commit, commit(key, binding))) throw GeneralSecurityException("key commitment")
    return gcm(Cipher.DECRYPT_MODE, key, binding, payload)
  }

  /** Відбиток, який звіряє людина: охоплює обидва ключі особистості. */
  fun fingerprint(identity: ByteArray, pq: ByteArray): String {
    val hash = SHA3Digest(512)
    fun add(b: ByteArray) = hash.update(b, 0, b.size)
    add("monocles:omemo2:ik:v2".toByteArray())
    for (key in listOf(identity, pq)) { add(ByteBuffer.allocate(4).putInt(key.size).array()); add(key) }
    val out = ByteArray(64)
    hash.doFinal(out, 0)
    return out.joinToString("") { "%02x".format(it) }
  }
}
