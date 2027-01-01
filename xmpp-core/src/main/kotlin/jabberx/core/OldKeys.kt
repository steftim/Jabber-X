package jabberx.core

import org.whispersystems.libsignal.IdentityKey
import org.whispersystems.libsignal.IdentityKeyPair
import org.whispersystems.libsignal.InvalidKeyIdException
import org.whispersystems.libsignal.SignalProtocolAddress
import org.whispersystems.libsignal.state.IdentityKeyStore
import org.whispersystems.libsignal.state.PreKeyRecord
import org.whispersystems.libsignal.state.SessionRecord
import org.whispersystems.libsignal.state.SignalProtocolStore
import org.whispersystems.libsignal.state.SignedPreKeyRecord

internal interface OldRing {
  /** Аргументи ті самі, що й у [KeyRing.open]. */
  fun open(jid: String, address: String, s: Sealed, millis: Long): Opened
}

/** Те саме, що [OldKeys], для PQ-OMEMO2. */
internal class OldPqKeys(private val store: Store, override val device: Int, private val current: PqKeys) : PqRing, OldRing {
  override val identity = get(Store.OldKind.PQ_IDENTITY)!!

  private fun get(kind: Store.OldKind, id: Int = 0, name: String = "") = store.oldKey(device, kind, name, id)
  override fun open(jid: String, address: String, s: Sealed, millis: Long) = current.open(this, jid, address, s, millis)
  override fun session(jid: String, device: Int) = get(Store.OldKind.PQ_SESSION, device, jid)
  override fun setSession(jid: String, device: Int, record: ByteArray) = store.setOldKey(this.device, Store.OldKind.PQ_SESSION, jid, device, record)
  override fun key(id: Int, kind: Store.PqKind) = get(when (kind) { Store.PqKind.PRE -> Store.OldKind.PQ_PRE; Store.PqKind.SIGNED -> Store.OldKind.PQ_SIGNED; else -> Store.OldKind.PQ_KEM }, id)
  override fun use(id: Int) {}
  // У копії monocles не сказано, який ключ у кого з пристроїв. Тоді автора засвідчує лише сам сеанс
  override fun peer(jid: String, device: Int) = get(Store.OldKind.PQ_PEER, device, jid) ?: ByteArray(0)
  override fun remember(jid: String, device: Int, identity: ByteArray) = store.setOldKey(this.device, Store.OldKind.PQ_PEER, jid, device, identity)
}

/**
 * Ключі іншого власного пристрою, взяті з резервної копії. Ними лише читають: писати від імені пристрою, який
 * може ще працювати, означало б зіпсувати його сеанси.
 */
internal class OldKeys(private val store: Store, val device: Int) : SignalProtocolStore, OldRing {
  private val identity = IdentityKeyPair(get(Store.OldKind.IDENTITY)!!)

  private fun get(kind: Store.OldKind, id: Int = 0, name: String = "") = store.oldKey(device, kind, name, id)
  private fun set(kind: Store.OldKind, id: Int, record: ByteArray, name: String = "") = store.setOldKey(device, kind, name, id, record)

  override fun open(jid: String, address: String, s: Sealed, millis: Long) = OmemoKeys.open(this, device, jid, s)

  override fun getIdentityKeyPair() = identity
  override fun getLocalRegistrationId() = device
  // Ключі співрозмовників підтверджує людина, коли з ними починає говорити цей пристрій
  override fun saveIdentity(a: SignalProtocolAddress, key: IdentityKey) = false
  override fun isTrustedIdentity(a: SignalProtocolAddress, key: IdentityKey, d: IdentityKeyStore.Direction) = true
  override fun getIdentity(a: SignalProtocolAddress): IdentityKey? = null

  override fun loadPreKey(id: Int) = PreKeyRecord(get(Store.OldKind.PRE, id) ?: throw InvalidKeyIdException("no key $id"))
  override fun storePreKey(id: Int, record: PreKeyRecord) = set(Store.OldKind.PRE, id, record.serialize())
  override fun containsPreKey(id: Int) = get(Store.OldKind.PRE, id) != null
  override fun removePreKey(id: Int) {}

  override fun loadSignedPreKey(id: Int) = SignedPreKeyRecord(get(Store.OldKind.SIGNED, id) ?: throw InvalidKeyIdException("no signed key $id"))
  override fun loadSignedPreKeys() = emptyList<SignedPreKeyRecord>()
  override fun storeSignedPreKey(id: Int, record: SignedPreKeyRecord) = set(Store.OldKind.SIGNED, id, record.serialize())
  override fun containsSignedPreKey(id: Int) = get(Store.OldKind.SIGNED, id) != null
  override fun removeSignedPreKey(id: Int) {}

  override fun loadSession(a: SignalProtocolAddress) = get(Store.OldKind.SESSION, a.deviceId, a.name)?.let(::SessionRecord) ?: SessionRecord()
  override fun getSubDeviceSessions(name: String) = emptyList<Int>()
  override fun storeSession(a: SignalProtocolAddress, record: SessionRecord) = set(Store.OldKind.SESSION, a.deviceId, record.serialize(), a.name)
  override fun containsSession(a: SignalProtocolAddress) = get(Store.OldKind.SESSION, a.deviceId, a.name) != null
  override fun deleteSession(a: SignalProtocolAddress) {}
  override fun deleteAllSessions(name: String) {}
}
