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
  /** Новий ключ: перш ніж для нього шифрувати, треба спитати людину. */
  UNDECIDED,
  /** Людина прийняла його, не звіряючи відбитка. */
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
internal class OmemoKeys(private val store: Store) : SignalProtocolStore, KeyRing {
  private val table = store.omemo
  private val identity: IdentityKeyPair
  /** Номер власного пристрою. */
  override val device: Int
  private val random = SecureRandom()

  init {
    val saved = store.option(IDENTITY)
    if (saved != null) {
      val raw = if (saved.startsWith(VAULT_PREFIX)) Base64.decode(Core.vault.decrypt(Base64.decode(saved.removePrefix(VAULT_PREFIX), Base64.NO_WRAP)), Base64.NO_WRAP)
        else Base64.decode(saved, Base64.NO_WRAP)
      identity = IdentityKeyPair(raw)
      device = store.option(DEVICE)!!.toInt()
      if (!saved.startsWith(VAULT_PREFIX)) store.setOption(IDENTITY, sealSecret(raw))
    } else {
      identity = KeyHelper.generateIdentityKeyPair()
      device = 1 + random.nextInt(Int.MAX_VALUE - 1)
      store.transaction {
        store.setOption(IDENTITY, sealSecret(identity.serialize()))
        store.setOption(DEVICE, device.toString())
      }
    }
  }

  private fun sealSecret(bytes: ByteArray) =
    VAULT_PREFIX + Base64.encodeToString(Core.vault.encrypt(Base64.encodeToString(bytes, Base64.NO_WRAP)), Base64.NO_WRAP)

  override val publicKey: ByteArray get() = identity.publicKey.serialize()
  override val ownFingerprint get() = DeviceRow.fingerprintOf(publicKey)
  override fun fingerprint(d: DeviceRow) = d.fingerprint

  /** Копія для [Backup]. */
  fun copy() = Backup.Keys(device, identity.serialize(), store.preKeys().toMap(), store.signedKeys().associate { it.first to it.second }, store.omemoSessions())

  // Опубліковане

  /** Доповнює запас одноразових ключів і час від часу змінює підписаний. */
  override fun refill(now: Long) = store.transaction {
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

  override fun bundle(): Bundle {
    val signed = SignedPreKeyRecord(store.signedKeys().first().second)
    return Bundle(signed.id, signed.keyPair.publicKey.serialize(), signed.signature, publicKey,
      store.preKeys().associate { (id, record) -> id to PreKeyRecord(record).keyPair.publicKey.serialize() })
  }

  override fun hasUsed() = store.usedPreKeys() > 0
  override fun dropUsed() = store.dropUsedPreKeys()

  // Сеанси

  private fun address(jid: String, device: Int) = SignalProtocolAddress(jid, device)

  override fun hasSession(jid: String, device: Int) = table.session(jid, device) != null

  /** Починає новий сеанс; виняток, якщо ключі пошкоджені або підпис хибний. */
  override fun start(jid: String, device: Int, b: Bundle) {
    val ids = b.preKeys.keys.toList()
    require(ids.isNotEmpty()) { "no one-time keys" }
    val id = ids[random.nextInt(ids.size)]
    SessionBuilder(this, address(jid, device)).process(PreKeyBundle(0, device, id, Curve.decodePoint(b.preKeys.getValue(id), 0),
      b.signedId, Curve.decodePoint(b.signedKey, 0), b.signature, IdentityKey(b.identity, 0)))
  }

  override fun seal(o: Outgoing?, address: String, to: List<Pair<String, Int>>) = seal(o?.let(Annotations::text)?.toByteArray(), to)

  /** Шифрує [text] для пристроїв, з якими вже є сеанси. Без тексту повідомлення лише підтверджує сеанс. */
  fun seal(text: ByteArray?, to: List<Pair<String, Int>>): Sealed {
    val key = ByteArray(16).also(random::nextBytes)
    val iv = ByteArray(12).also(random::nextBytes)
    var payload: ByteArray? = null
    var secret = key
    if (text != null) {
      val out = cipher(Cipher.ENCRYPT_MODE, key, iv).doFinal(text)
      payload = out.copyOf(text.size)
      secret = key + out.copyOfRange(text.size, out.size)
    }
    val keys = to.map { (jid, device) ->
      val m = SessionCipher(this, address(jid, device)).encrypt(secret)
      Sealed.Key(device, m.type == CiphertextMessage.PREKEY_TYPE, m.serialize())
    }
    return Sealed(device, keys, iv, payload)
  }

  override fun open(jid: String, address: String, s: Sealed, millis: Long) = open(jid, s)
  fun open(jid: String, s: Sealed) = open(this, device, jid, s)

  // Сховище бібліотеки

  override fun getIdentityKeyPair() = identity
  override fun getLocalRegistrationId() = device

  override fun saveIdentity(a: SignalProtocolAddress, key: IdentityKey) = table.remember(a.name, a.deviceId, key.serialize())
  // Кому можна писати, вирішує Omemo; на вхід не дозволяємо тихо замінити довірений/перевірений ключ пристрою (SEC-03)
  override fun isTrustedIdentity(a: SignalProtocolAddress, key: IdentityKey, d: IdentityKeyStore.Direction): Boolean {
    if (d != IdentityKeyStore.Direction.RECEIVING) return true
    val old = table.device(a.name, a.deviceId)
    return old?.identity == null || !old.isUsable || old.identity.contentEquals(key.serialize())
  }
  override fun getIdentity(a: SignalProtocolAddress) = table.device(a.name, a.deviceId)?.identity?.let { IdentityKey(it, 0) }

  override fun loadPreKey(id: Int) = PreKeyRecord(store.preKey(id) ?: throw InvalidKeyIdException("no key $id"))
  override fun storePreKey(id: Int, record: PreKeyRecord) = store.addPreKey(id, record.serialize())
  override fun containsPreKey(id: Int) = store.preKey(id) != null
  /** Під час синхронізації той самий ключ може знадобитися ще раз, тому стирається він після неї. */
  override fun removePreKey(id: Int) = store.usePreKey(id)

  override fun loadSession(a: SignalProtocolAddress) = table.session(a.name, a.deviceId)?.let(::SessionRecord) ?: SessionRecord()
  override fun getSubDeviceSessions(name: String): List<Int> = table.devices(name).map { it.device }.filter { hasSession(name, it) }
  override fun storeSession(a: SignalProtocolAddress, record: SessionRecord) = table.setSession(a.name, a.deviceId, record.serialize())
  override fun containsSession(a: SignalProtocolAddress) = hasSession(a.name, a.deviceId)
  override fun deleteSession(a: SignalProtocolAddress) = table.removeSession(a.name, a.deviceId)
  override fun deleteAllSessions(name: String) = table.devices(name).forEach { table.removeSession(name, it.device) }

  override fun loadSignedPreKey(id: Int) =
    SignedPreKeyRecord(store.signedKeys().firstOrNull { it.first == id }?.second ?: throw InvalidKeyIdException("no signed key $id"))
  override fun loadSignedPreKeys() = store.signedKeys().map { SignedPreKeyRecord(it.second) }
  override fun storeSignedPreKey(id: Int, record: SignedPreKeyRecord) = store.addSignedKey(id, record.serialize(), record.timestamp)
  override fun containsSignedPreKey(id: Int) = store.signedKeys().any { it.first == id }
  override fun removeSignedPreKey(id: Int) = store.removeSignedKey(id)

  companion object {
    /** Кожне повідомлення відкривається лише раз: після цього його ключа вже немає. */
    fun open(protocol: SignalProtocolStore, device: Int, jid: String, s: Sealed): Opened {
      val mine = s.keys.filter { it.device == device }.take(MAX_ATTEMPTS)
      if (mine.isEmpty()) return if (s.payload == null) Opened.Empty else Opened.Unreadable(false, "not for this device")
      var failure: Throwable? = null
      // Номер пристрою в іншого учасника кімнати може випадково збігтися з нашим
      for (key in mine) {
        val secret = try {
          val session = SessionCipher(protocol, SignalProtocolAddress(jid, s.device))
          if (key.isPreKey) session.decrypt(PreKeySignalMessage(key.data)) else session.decrypt(SignalMessage(key.data))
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
        // Виняток тут зупинив би всю сторінку архіву (SEC-26)
        if (s.iv.size !in 12..16) return Opened.Unreadable(false, "bad iv")
        return try {
          // У давніх клієнтів мітка справжності лежить наприкінці самого тексту
          Opened.Text(String(cipher(Cipher.DECRYPT_MODE, secret.copyOf(16), s.iv).doFinal(payload + secret.drop(16)), Charsets.UTF_8))
        } catch (e: GeneralSecurityException) {
          Opened.Unreadable(false, "${e.javaClass.simpleName}")
        }
      }
      return Opened.Unreadable(true, "${failure?.javaClass?.simpleName}: ${failure?.message}")
    }

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray) =
      Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }

    private const val IDENTITY = "omemo_identity"
    private const val VAULT_PREFIX = "v1:"
    private const val DEVICE = "omemo_device"
    private const val NEXT = "omemo_next"
    private const val PRE_KEYS = 100
    private const val MAX_ID = 0xffffff - 1
    private const val MAX_ATTEMPTS = 8
    private const val SIGNED_MILLIS = 30L * 24 * 3600 * 1000
  }
}
