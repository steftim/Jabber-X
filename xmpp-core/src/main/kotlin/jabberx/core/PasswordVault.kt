package jabberx.core

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Calendar
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.x500.X500Principal

/** Шифрування пароля перед записом у базу. */
interface PasswordVault {
  fun encrypt(password: String): ByteArray
  fun decrypt(data: ByteArray): String
}

/** AES-GCM із ключем в Android Keystore: прочитати базу без цього пристрою недостатньо. */
object KeystoreVault : PasswordVault {
  private const val ALIAS = "jabberx_password"
  private const val IV_SIZE = 12
  @Volatile internal var context: Context? = null

  private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

  @RequiresApi(Build.VERSION_CODES.M)
  private fun key(): SecretKey {
    (store().getKey(ALIAS, null) as? SecretKey)?.let { return it }
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(
      KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build()
    )
    return generator.generateKey()
  }

  override fun encrypt(password: String): ByteArray {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return Wrapped.encrypt(password.toByteArray())
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key())
    return cipher.iv + cipher.doFinal(password.toByteArray())
  }

  override fun decrypt(data: ByteArray): String {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return String(Wrapped.decrypt(data))
    // Систему могли оновити з Android 5, а пароль записано ще там
    if (data.size > Wrapped.OVERHEAD && store().containsAlias(Wrapped.ALIAS)) try { return String(Wrapped.decrypt(data)) } catch (_: GeneralSecurityException) { }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, IV_SIZE))
    return String(cipher.doFinal(data, IV_SIZE, data.size - IV_SIZE))
  }

  /** Android 5 тримає у сховищі лише ключі RSA, тож разовий ключ AES загорнуто таким ключем і записано перед паролем. */
  private object Wrapped {
    const val ALIAS = "jabberx_password_rsa"
    private const val WRAPPED = 256
    const val OVERHEAD = WRAPPED + IV_SIZE + 16

    @Suppress("DEPRECATION")
    private fun create() {
      val from = Calendar.getInstance().apply { add(Calendar.YEAR, -1) }
      val to = Calendar.getInstance().apply { add(Calendar.YEAR, 50) }
      KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").apply {
        initialize(android.security.KeyPairGeneratorSpec.Builder(context!!).setAlias(ALIAS).setKeySize(2048)
          .setSubject(X500Principal("CN=JabberX")).setSerialNumber(BigInteger.ONE).setStartDate(from.time).setEndDate(to.time).build())
      }.generateKeyPair()
    }

    private fun rsa() = Cipher.getInstance("RSA/ECB/PKCS1Padding")

    fun encrypt(data: ByteArray): ByteArray {
      if (!store().containsAlias(ALIAS)) create()
      val key = ByteArray(32).also(SecureRandom()::nextBytes)
      val iv = ByteArray(IV_SIZE).also(SecureRandom()::nextBytes)
      val wrapped = rsa().run { init(Cipher.ENCRYPT_MODE, store().getCertificate(ALIAS).publicKey); doFinal(key) }
      return wrapped + iv + cipher(Cipher.ENCRYPT_MODE, key, iv).doFinal(data)
    }

    fun decrypt(data: ByteArray): ByteArray {
      if (data.size < OVERHEAD) throw GeneralSecurityException("Too short")
      val key = rsa().run { init(Cipher.DECRYPT_MODE, store().getKey(ALIAS, null)); doFinal(data, 0, WRAPPED) }
      return cipher(Cipher.DECRYPT_MODE, key, data.copyOfRange(WRAPPED, WRAPPED + IV_SIZE)).doFinal(data, WRAPPED + IV_SIZE, data.size - WRAPPED - IV_SIZE)
    }

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray) =
      Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
  }
}
