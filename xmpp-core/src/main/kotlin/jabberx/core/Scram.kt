package jabberx.core

import android.util.Base64
import org.jivesoftware.smack.SmackException
import org.jivesoftware.smack.sasl.SASLMechanism
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.callback.CallbackHandler
import kotlin.experimental.xor

// За зразком Scram.kt із Homin (Blackflexxy, GPL-3.0)

/** Розмова SCRAM (RFC 5802): пароль серверові не показується, а сервер доводить, що теж його знає. */
internal class ScramTalk(private val bits: Int, user: String, private val password: String, private val binding: Binding, private val nonce: String = newNonce()) {
  private val bare = "n=${user.replace("=", "=3D").replace(",", "=2C")},r=$nonce"
  private var expected: ByteArray? = null
  var isVerified = false
    private set

  fun first() = binding.header + bare

  /** Відповідь на виклик сервера або null після перевірки його підпису. */
  fun answer(challenge: String): String? {
    val values = challenge.split(',').filter { it.length > 1 && it[1] == '=' }.associate { it[0] to it.substring(2) }
    expected?.let {
      if (!MessageDigest.isEqual(decode(values['v']), it)) fail("The server doesn’t know the password")
      isVerified = true
      return null
    }
    val full = values['r'].orEmpty()
    val rounds = values['i']?.toIntOrNull() ?: 0
    if ('m' in values) fail("Unknown SCRAM extension")
    if (!full.startsWith(nonce) || full.length == nonce.length) fail("Wrong SCRAM nonce")
    if (rounds !in ROUNDS) fail("Wrong number of SCRAM rounds: $rounds")
    val last = "c=${encode(binding.header.toByteArray() + binding.data)},r=$full"
    val salted = salted(decode(values['s']), rounds)
    val signed = "$bare,$challenge,$last".toByteArray()
    val key = hmac(salted, "Client Key".toByteArray())
    val signature = hmac(MessageDigest.getInstance("SHA-$bits").digest(key), signed)
    expected = hmac(hmac(salted, "Server Key".toByteArray()), signed)
    return "$last,p=" + encode(ByteArray(key.size) { key[it] xor signature[it] })
  }

  private fun hmac(key: ByteArray, data: ByteArray) = mac(key).doFinal(data)
  private fun mac(key: ByteArray) = Mac.getInstance("HmacSHA$bits").apply { init(SecretKeySpec(key, algorithm)) }

  /** PBKDF2; в Android 5 її є лише для SHA-1. */
  private fun salted(salt: ByteArray, rounds: Int): ByteArray {
    if (password.isEmpty() || salt.isEmpty()) fail("Nothing to sign in with")
    val mac = mac(password.toByteArray())
    var block = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
    val result = block.copyOf()
    repeat(rounds - 1) {
      block = mac.doFinal(block)
      for (i in result.indices) result[i] = result[i] xor block[i]
    }
    return result
  }

  private fun encode(data: ByteArray) = Base64.encodeToString(data, Base64.NO_WRAP)
  private fun decode(text: String?): ByteArray = try { Base64.decode(text.orEmpty(), Base64.DEFAULT) } catch (_: IllegalArgumentException) { fail("Wrong SCRAM answer") }

  companion object {
    /** Менше: пароль надто легко підібрати; більше: сервер змусив би пристрій рахувати без кінця. */
    private val ROUNDS = 4096..10_000_000
    private fun newNonce() = Base64.encodeToString(ByteArray(24).also { SecureRandom().nextBytes(it) }, Base64.NO_WRAP)
    private fun fail(text: String): Nothing = throw SmackException.SmackSaslException(text)
  }
}

/** SCRAM для Smack: там є лише SHA-1, а прив'язка до каналу не працює з TLS 1.3. */
internal class Scram(private val bits: Int, private val isPlus: Boolean) : SASLMechanism() {
  private lateinit var talk: ScramTalk

  override fun getName() = "SCRAM-SHA-$bits" + if (isPlus) Binding.PLUS else ""
  /** Менше число Smack вибирає раніше. */
  override fun getPriority() = (if (isPlus) 50 else 100) - bits / 64
  override fun newInstance() = Scram(bits, isPlus)
  override fun authenticateInternal(handler: CallbackHandler) = throw UnsupportedOperationException()

  override fun getAuthenticationText(): ByteArray {
    val binding = (connection as GuardedConnection).binding
    if (binding.isUsed != isPlus) throw SmackException.SmackSaslException("Wrong channel binding")
    talk = ScramTalk(bits, saslPrep(authenticationId), saslPrep(password), binding)
    return talk.first().toByteArray()
  }

  override fun evaluateChallenge(challenge: ByteArray) = talk.answer(String(challenge))?.toByteArray()

  override fun checkIfSuccessfulOrThrow() {
    if (!talk.isVerified) throw SmackException.SmackSaslException("The server hasn’t proved that it knows the password")
  }

  companion object {
    private val HASHES = listOf(512, 256, 1)
    val NAMES = HASHES.map { "SCRAM-SHA-$it" }
    val PLUS_NAMES = NAMES.map { it + Binding.PLUS }
    fun all() = HASHES.flatMap { listOf(Scram(it, true), Scram(it, false)) }
  }
}
