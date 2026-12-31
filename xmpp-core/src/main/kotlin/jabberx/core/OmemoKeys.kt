package jabberx.core

import android.util.Base64
import org.whispersystems.libsignal.DuplicateMessageException
import org.whispersystems.libsignal.IdentityKey
import org.whispersystems.libsignal.IdentityKeyPair
import org.whispersystems.libsignal.InvalidKeyIdException
import org.whispersystems.libsignal.SessionBuilder
import org.whispersystems.libsignal.SessionCipher
import org.whispersystems.libsignal.SignalProtocolAddress
import org.whispersystems.libsignal.ecc.Curve
import org.whispersystems.libsignal.protocol.CiphertextMessage
import org.whispersystems.libsignal.protocol.PreKeySignalMessage
import org.whispersystems.libsignal.protocol.SignalMessage
import org.whispersystems.libsignal.state.IdentityKeyStore
import org.whispersystems.libsignal.state.PreKeyBundle
import org.whispersystems.libsignal.state.PreKeyRecord
import org.whispersystems.libsignal.state.SessionRecord
import org.whispersystems.libsignal.state.SignalProtocolStore
import org.whispersystems.libsignal.state.SignedPreKeyRecord
import org.whispersystems.libsignal.util.KeyHelper
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class KeyTrust {
  /** Новий ключ людини, пристрій якої вже перевіряли вручну: спершу треба підтвердити. */
  UNDECIDED,
  /** Прийнято без перевірки. */
  TRUSTED,
  /** Відбиток звірено вручну. */
  VERIFIED,
  DISTRUSTED,
}

/** Пристрій людини; [identity] відомий після першого сеансу. */
class DeviceRow(val jid: String, val device: Int, val identity: ByteArray?, val trust: KeyTrust, /** Є в опублікованому списку. */ val isActive: Boolean, val seen: Long) {
  val isUsable get() = trust == KeyTrust.TRUSTED || trust == KeyTrust.VERIFIED
  /** Відбиток у тому самому вигляді, що й у Conversations. */
  val fingerprint get() = identity?.let(::fingerprintOf).orEmpty()

  companion object {
    /** Перший байт ключа лише позначає тип кривої. */
    fun fingerprintOf(identity: ByteArray) = identity.drop(1).joinToString("") { "%02x".format(it) }
  }
}

/** Ключі та сеанси власного пристрою: сам криптографічний протокол, без мережі. Викликається в [CoreThread]. */
internal class OmemoKeys(private val store: Store) : SignalProtocolStore {
  private val identity: IdentityKeyPair
  /** Номер власного пристрою. */
  val device: Int
  private val random = SecureRandom()

  init {
    val saved = store.option(IDENTITY)
    if (saved != null) {
      identity = IdentityKeyPair(Base64.decode(saved, Base64.NO_WRAP))
      device = store.option(DEVICE)!!.toInt()
    } else {
      identity = KeyHelper.generateIdentityKeyPair()
      device = 1 + random.nextInt(Int.MAX_VALUE - 1)
      store.transaction {
        store.setOption(IDENTITY, Base64.encodeToString(identity.serialize(), Base64.NO_WRAP))
        store.setOption(DEVICE, device.toString())
      }
    }
  }

  val publicKey: ByteArray get() = identity.publicKey.serialize()

  // Опубліковане

  /** Доповнює запас одноразових ключів і час від часу змінює підписаний. */
  fun refill(now: Long = System.currentTimeMillis()) = store.transaction {
    val left = store.preKeys().size
    if (left < PRE_KEYS) {
      var id = store.option(NEXT)?.toIntOrNull() ?: 1
      repeat(PRE_KEYS - left) {
        store.addPreKey(id, PreKeyRecord(id, Curve.generateKeyPair()).serialize())
        id = if (id >= MAX_ID) 1 else id + 1
      }
      store.setOption(NEXT, id.toString())
    }
    val signed = store.signedKeys()
    if (signed.isEmpty() || now - signed.first().third > SIGNED_MILLIS) {
      val id = (signed.maxOfOrNull { it.first } ?: 0) % MAX_ID + 1
      store.addSignedKey(id, KeyHelper.generateSignedPreKey(identity, id).serialize(), now)
      // Старі ще потрібні повідомленням, які досі в дорозі
      signed.drop(2).forEach { store.removeSignedKey(it.first) }
    }
  }

  fun bundle(): Bundle {
    val signed = SignedPreKeyRecord(store.signedKeys().first().second)
    return Bundle(signed.id, signed.keyPair.publicKey.serialize(), signed.signature, publicKey,
      store.preKeys().associate { (id, record) -> id to PreKeyRecord(record).keyPair.publicKey.serialize() })
  }

  // Сеанси

  private fun address(jid: String, device: Int) = SignalProtocolAddress(jid, device)

  fun hasSession(jid: String, device: Int) = store.session(jid, device) != null

  /** Починає новий сеанс; виняток, якщо ключі пошкоджені або підпис хибний. */
  fun start(jid: String, device: Int, b: Bundle) {
    val ids = b.preKeys.keys.toList()
    require(ids.isNotEmpty()) { "no one-time keys" }
    val id = ids[random.nextInt(ids.size)]
    SessionBuilder(this, address(jid, device)).process(PreKeyBundle(0, device, id, Curve.decodePoint(b.preKeys.getValue(id), 0),
      b.signedId, Curve.decodePoint(b.signedKey, 0), b.signature, IdentityKey(b.identity, 0)))
  }

  /** Шифрує [text] для пристроїв, з якими вже є сеанси. Без тексту повідомлення лише підтверджує сеанс. */
  fun seal(text: ByteArray?, to: List<Pair<String, Int>>): Sealed {
    val key = ByteArray(16).also(random::nextBytes)
    val iv = ByteArray(12).also(random::nextBytes)
    var payload: ByteArray? = null
    var secret = key
    if (text != null) {
      val out = gcm(Cipher.ENCRYPT_MODE, key, iv).doFinal(text)
      payload = out.copyOf(text.size)
      secret = key + out.copyOfRange(text.size, out.size)
    }
    val keys = to.map { (jid, device) ->
      val m = SessionCipher(this, address(jid, device)).encrypt(secret)
      Sealed.Key(device, m.type == CiphertextMessage.PREKEY_TYPE, m.serialize())
    }
    return Sealed(device, keys, iv, payload)
  }

  sealed interface Opened {
    class Text(val text: String) : Opened
    /** Службове повідомлення сеансу. */
    object Empty : Opened
    object Duplicate : Opened
    /** [isBroken]: сеанс зіпсовано, його варто почати заново. */
    class Unreadable(val isBroken: Boolean, val reason: String) : Opened
  }

  /** Кожне повідомлення відкривається лише раз: після цього його ключа вже немає. */
  fun open(jid: String, s: Sealed): Opened {
    val mine = s.keys.filter { it.device == device }
    if (mine.isEmpty()) return if (s.payload == null) Opened.Empty else Opened.Unreadable(false, "not for this device")
    var failure: Throwable? = null
    // Номер пристрою в іншого учасника кімнати може випадково збігтися з нашим
    for (key in mine) {
      val secret = try {
        val cipher = SessionCipher(this, address(jid, s.device))
        if (key.isPreKey) cipher.decrypt(PreKeySignalMessage(key.data)) else cipher.decrypt(SignalMessage(key.data))
      } catch (_: DuplicateMessageException) {
        return Opened.Duplicate
      } catch (e: Exception) {
        failure = e
        continue
      } catch (e: AssertionError) {
        failure = e
        continue
      }
      val payload = s.payload ?: return Opened.Empty
      if (secret.size < 16) return Opened.Unreadable(false, "bad key")
      return try {
        // У давніх клієнтів мітка справжності лежить наприкінці самого тексту
        Opened.Text(String(gcm(Cipher.DECRYPT_MODE, secret.copyOf(16), s.iv).doFinal(payload + secret.drop(16)), Charsets.UTF_8))
      } catch (e: GeneralSecurityException) {
        Opened.Unreadable(false, "${e.javaClass.simpleName}")
      }
    }
    return Opened.Unreadable(true, "${failure?.javaClass?.simpleName}: ${failure?.message}")
  }

  private fun gcm(mode: Int, key: ByteArray, iv: ByteArray) =
    Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }

  // Сховище бібліотеки

  override fun getIdentityKeyPair() = identity
  override fun getLocalRegistrationId() = device

  /** Довіряємо новим ключам, доки жоден ключ людини не перевірено вручну. */
  override fun saveIdentity(a: SignalProtocolAddress, key: IdentityKey): Boolean {
    val new = key.serialize()
    val old = store.device(a.name, a.deviceId)
    if (old?.identity != null && old.identity.contentEquals(new)) return false
    val trust = when {
      old?.identity != null && old.trust != KeyTrust.TRUSTED -> if (old.trust == KeyTrust.DISTRUSTED) KeyTrust.DISTRUSTED else KeyTrust.UNDECIDED
      store.devices(a.name).any { it.trust == KeyTrust.VERIFIED } -> KeyTrust.UNDECIDED
      else -> KeyTrust.TRUSTED
    }
    store.setDevice(DeviceRow(a.name, a.deviceId, new, trust, old?.isActive ?: true, System.currentTimeMillis()))
    return old?.identity != null
  }
  // Кому можна писати, вирішує Omemo ще до шифрування
  override fun isTrustedIdentity(a: SignalProtocolAddress, key: IdentityKey, d: IdentityKeyStore.Direction) = true
  override fun getIdentity(a: SignalProtocolAddress) = store.device(a.name, a.deviceId)?.identity?.let { IdentityKey(it, 0) }

  override fun loadPreKey(id: Int) = PreKeyRecord(store.preKey(id) ?: throw InvalidKeyIdException("no key $id"))
  override fun storePreKey(id: Int, record: PreKeyRecord) = store.addPreKey(id, record.serialize())
  override fun containsPreKey(id: Int) = store.preKey(id) != null
  /** Під час синхронізації той самий ключ може знадобитися ще раз, тому стирається він після неї. */
  override fun removePreKey(id: Int) = store.usePreKey(id)

  override fun loadSession(a: SignalProtocolAddress) = store.session(a.name, a.deviceId)?.let(::SessionRecord) ?: SessionRecord()
  override fun getSubDeviceSessions(name: String): List<Int> = store.devices(name).map { it.device }.filter { hasSession(name, it) }
  override fun storeSession(a: SignalProtocolAddress, record: SessionRecord) = store.setSession(a.name, a.deviceId, record.serialize())
  override fun containsSession(a: SignalProtocolAddress) = hasSession(a.name, a.deviceId)
  override fun deleteSession(a: SignalProtocolAddress) = store.removeSession(a.name, a.deviceId)
  override fun deleteAllSessions(name: String) = store.devices(name).forEach { store.removeSession(name, it.device) }

  override fun loadSignedPreKey(id: Int) =
    SignedPreKeyRecord(store.signedKeys().firstOrNull { it.first == id }?.second ?: throw InvalidKeyIdException("no signed key $id"))
  override fun loadSignedPreKeys() = store.signedKeys().map { SignedPreKeyRecord(it.second) }
  override fun storeSignedPreKey(id: Int, record: SignedPreKeyRecord) = store.addSignedKey(id, record.serialize(), record.timestamp)
  override fun containsSignedPreKey(id: Int) = store.signedKeys().any { it.first == id }
  override fun removeSignedPreKey(id: Int) = store.removeSignedKey(id)

  private companion object {
    const val IDENTITY = "omemo_identity"
    const val DEVICE = "omemo_device"
    const val NEXT = "omemo_next"
    const val PRE_KEYS = 100
    const val MAX_ID = 0xffffff - 1
    const val SIGNED_MILLIS = 30L * 24 * 3600 * 1000
  }
}
