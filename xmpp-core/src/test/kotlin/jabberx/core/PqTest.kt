package jabberx.core

import org.jivesoftware.smack.android.AndroidSmackInitializer
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.StanzaBuilder
import org.jivesoftware.smack.packet.XmlEnvironment
import org.jivesoftware.smack.parsing.StandardExtensionElementProvider
import org.jivesoftware.smack.util.PacketParserUtils
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.jxmpp.JxmppContext
import org.jxmpp.jid.impl.JidCreate
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/** PQ-OMEMO2: приклади зі специфікації та розмова двох пристроїв крізь справжній XML. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PqTest {
  private val directory = File.createTempFile("post-quantum", "").apply { delete(); mkdirs() }
  @Before fun start() {
    Core.vault = object : PasswordVault { override fun encrypt(password: String) = password.toByteArray(); override fun decrypt(data: ByteArray) = String(data) }
    AndroidSmackInitializer.initialize(RuntimeEnvironment.getApplication()); Annotations.register(); assertTrue(PqNative.isAvailable)
  }

  private val A = "alice@example.com"
  private val B = "bob@example.com"
  private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
  private fun tree(xml: String) = StandardExtensionElementProvider.INSTANCE.parse(PacketParserUtils.getParserFor(xml), null, JxmppContext.getDefaultContext())

  private inner class Side(val jid: String, name: String = jid) {
    val store = Store(File(directory, name))
    var keys = PqKeys(store, jid).apply { refill() }
    fun bundle() = PqXml.bundle(tree(PqXml.bundle(keys.bundle())))!!
    fun meet(o: Side) = apply { keys.start(o.jid, o.keys.device, o.bundle()) }
    fun seal(text: String, vararg to: Side) = keys.seal(Outgoing(to[0].jid, "id", false, text), to[0].jid, to.map { it.jid to it.keys.device })
    fun open(from: Side, s: Sealed, address: String = jid, millis: Long = System.currentTimeMillis()) = keys.open(from.jid, address, s, millis)
    fun read(from: Side, s: Sealed) = open(from, s).let { (it as? Opened.Text)?.message?.body ?: (it as? Opened.Unreadable)?.reason ?: it.javaClass.simpleName }
  }

  private fun again(o: Outgoing): Pair<Message, String> {
    val m = StanzaBuilder.buildMessage(o.stanzaId).to(JidCreate.from(o.to)).ofType(Message.Type.chat)
    Annotations.write(m, o)
    val xml = m.build().toXML().toString()
    return PacketParserUtils.parseMessage(PacketParserUtils.getParserFor(xml.replaceFirst("<message ", "<message xmlns='jabber:client' ")), XmlEnvironment.EMPTY, JxmppContext.getDefaultContext()) to xml
  }
  private fun wire(s: Sealed) = PqXml.read(again(Outgoing(B, "x", false, sealed = s)).first)!!

  @Test fun specificationVectors() {
    val key = ByteArray(32) { 7 }
    val binding = PqPayload.binding(A, B, 42)
    assertEquals("e04e685382db88563a43d2a5d55218bf917b5b57989b377636d88cf7f479bfc531b5a1a87a4eeef2909d8510a27f0b83e9f183361686ad5a3b00194794bde224", hex(PqPayload.commit(key, binding)))
    assertEquals("91d133b399016d8ed75e9e585ecdcd7ffb1c95b9b364e188784ccbab610d97e7" + "058b5c01dd3d1eac0e564269", hex(PqPayload.derive(key, binding)))
    assertEquals("6b6ea370b7cbc0078f992487b235ab384a7f272b232e508a2d27da9b42f1def7f2def0daffbdfd91a33065c1e383473a1eacce6e5709833d286c5e399e19c77a",
      PqPayload.fingerprint(byteArrayOf(5) + ByteArray(32) { 0x11 }, ByteArray(2592) { 0x22 }))
    val sizes = mapOf(0 to 256, 255 to 256, 256 to 512, 1000 to 1024, 4095 to 4096, 4096 to 4352, 5000 to 5120, 10000 to 10240, 65536 to 67584, 100000 to 100352, 1000000 to 1015808)
    assertEquals(sizes, sizes.mapValues { Envelope.paddedSize(it.key) })
  }

  @Test fun envelopeKeepsOnlyWhatBelongsInside() {
    val o = Outgoing(B, "x", false, "текст <&> 'лапки' 😀\u0001", reply = Reply("r", A, "цитата"), replaces = "old")
    val bytes = Envelope.write(Annotations.content(o), A, B, 1_700_000_000_123)
    assertEquals(0, bytes.size % 256)
    val e = Envelope.read(bytes)
    assertEquals(listOf<Any>(A, B, 1_700_000_000_000), listOf(e.from, e.to, e.millis))
    val extra = Annotations.read(e.message)
    assertEquals("текст <&> 'лапки' 😀", extra.body); assertEquals("цитата", extra.reply!!.quote); assertEquals("old", extra.replaces)
    // Те, що має ставити лише сервер або сама станза, зсередини не приймається
    val forged = Envelope.read(Envelope.write("<body xmlns='jabber:client'>т</body><stanza-id xmlns='urn:xmpp:sid:0' by='x' id='1'/><occupant-id xmlns='urn:xmpp:occupant-id:0' id='1'/>" +
      "<store xmlns='urn:xmpp:hints'/><delay xmlns='urn:xmpp:delay' stamp='2020-01-01T00:00:00Z'/><encrypted xmlns='${PqXml.NS}'/>", A, B, 0)).message
    assertEquals("т", forged.body); assertEquals(1, forged.extensions.size)
    for (bad in listOf("", "<a/>", "<envelope xmlns='urn:xmpp:sce:1'><content/></envelope>", String(bytes).dropLast(3)))
      assertThrows(bad, IOException::class.java) { Envelope.read(bad.toByteArray()) }
  }

  @Test fun conversationThroughTheWire() {
    val a = Side(A); val b = Side(B).meet(a)
    val first = b.seal("привіт", a)
    assertTrue(first.keys.single().isPreKey); assertNotNull(first.pq!!.auth)
    val (m, xml) = again(Outgoing(A, "x", false, "привіт", replaces = "таємно", sealed = first))
    assertFalse("привіт" in xml || "таємно" in xml)
    assertEquals(PqXml.FALLBACK, m.body); assertEquals("", Annotations.read(m).body); assertNull(OmemoXml.read(m))
    val s = PqXml.read(m)!!
    assertEquals("привіт", a.read(b, s)); assertEquals("Duplicate", a.read(b, s)); assertTrue(a.keys.hasUsed())
    // Ключі обох знають одне одного однаково
    assertEquals(b.keys.ownFingerprint, a.keys.fingerprint(a.store.pq.device(B, b.keys.device)!!))
    assertEquals(a.keys.ownFingerprint, b.keys.fingerprint(b.store.pq.device(A, a.keys.device)!!))
    val answer = wire(a.seal("і тобі", b)); assertFalse(answer.keys.single().isPreKey); assertNull(answer.pq!!.auth); assertEquals("і тобі", b.read(a, answer))
    // Після перезапуску сеанс той самий; повідомлення можуть надійти не по черзі
    val three = List(3) { wire(b.seal("$it", a)) }; a.keys = PqKeys(a.store, A)
    assertEquals(listOf("2", "0", "1"), listOf(2, 0, 1).map { a.read(b, three[it]) })
    val empty = b.keys.seal(null, A, listOf(A to a.keys.device)); assertNotNull(empty.payload)
    assertTrue((a.open(b, wire(empty)) as Opened.Text).message!!.extensions.isEmpty())
  }

  @Test fun forgedMessagesAreRefused() {
    val a = Side(A); val b = Side(B).meet(a)
    fun Sealed.with(keys: List<Sealed.Key> = this.keys, payload: ByteArray? = this.payload, device: Int = this.device, pq: Sealed.Pq = this.pq!!) = Sealed(device, keys, iv, payload, pq)
    fun ByteArray.broken() = copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
    val s = b.seal("правда", a); val auth = s.pq!!.auth!!
    // Початок сеансу: без підпису, з чужим підписом, з іншим переліком отримувачів; нічого не зберігається
    val refused = listOf(s.with(pq = Sealed.Pq(s.pq.commit, null)), s.with(pq = Sealed.Pq(s.pq.commit, Sealed.Auth(auth.key, auth.signature.broken(), auth.identitySignature))),
      s.with(pq = Sealed.Pq(s.pq.commit, Sealed.Auth(auth.key, auth.signature, auth.identitySignature.broken()))),
      s.with(keys = s.keys + Sealed.Key(5, true, s.keys[0].data, "eve@example.com")))
    for (r in refused) { assertTrue(a.open(b, r) is Opened.Unreadable); assertFalse(a.keys.hasSession(B, b.keys.device)) }
    assertEquals("правда", a.read(b, s))
    b.open(a, a.seal("так", b))
    // Вміст: змінений, без зобов'язання щодо ключа, з іншого часу, для іншого чату
    for (change in listOf<(Sealed) -> Sealed>({ it.with(payload = it.payload!!.broken()) }, { it.with(pq = Sealed.Pq(null, null)) }, { it.with(pq = Sealed.Pq(it.pq!!.commit!!.broken(), null)) }))
      assertTrue(a.open(b, change(b.seal("зміна", a))) is Opened.Unreadable)
    assertEquals("sent at another time", (a.open(b, b.seal("давно", a), millis = System.currentTimeMillis() - 8L * 86_400_000) as Opened.Unreadable).reason)
    assertTrue(a.open(b, b.seal("кімната", a), address = "room@example.com") is Opened.Unreadable)
    assertEquals("досі працює", a.read(b, b.seal("досі працює", a)))
    // Зашифроване не для нас
    assertEquals("not for this device", (a.open(b, s.with(keys = s.keys.map { Sealed.Key(it.device, it.isPreKey, it.data, "eve@example.com") })) as Opened.Unreadable).reason)
  }

  @Test fun startIsNotReplayedAndIdentityIsPinned() {
    val a = Side(A); val b = Side(B).meet(a)
    val s = b.seal("раз", a); assertEquals("раз", a.read(b, s))
    a.store.pq.removeSession(B, b.keys.device)
    assertEquals("Duplicate", a.read(b, s))
    // Той самий звичайний ключ з іншим постквантовим: підміна
    a.store.pq.removeSession(B, b.keys.device)
    val copy = Side(B, "copy")
    for (name in listOf("pq_identity", "pq_identity_public")) copy.store.setOption(name, b.store.option(name)!!)
    copy.keys = PqKeys(copy.store, B)
    copy.store.pqKeys(Store.PqKind.KEM).forEach { copy.store.usePqKey(it.id) }; copy.keys.dropUsed()
    copy.keys.refill(System.currentTimeMillis() + 31L * 86_400_000)
    copy.meet(a)
    assertEquals("post-quantum identity changed", a.read(copy, copy.seal("два", a)))
    val refusal = assertThrows(IllegalStateException::class.java) { a.keys.start(B, copy.keys.device, copy.bundle()) }
    assertTrue(refusal.message, "changed" in refusal.message!!)
  }

  @Test fun bundleIsCheckedAndRotated() {
    val a = Side(A); val b = Side(B); val good = a.bundle()
    assertEquals(100, good.preKeys.size); assertEquals(32, good.pq!!.keys.size)
    val xml = PqXml.bundle(a.keys.bundle())
    for (broken in listOf(xml.replace("ML-DSA-87", "ML-DSA-44"), xml.replace(Regex("<pq-ik.*?</pq-ik>"), ""), xml.replace(Regex("<kem-spk .*?</kem-spk>"), ""))) assertNull(PqXml.bundle(tree(broken)))
    // Ключі з чужого набору: підпис не збігається
    val other = Side("eve@example.com").bundle()
    fun with(pq: Bundle.Pq) = Bundle(good.signedId, good.signedKey, good.signature, good.identity, good.preKeys, pq)
    val mixed = good.pq.run { listOf(Bundle.Pq(other.pq!!.last, keys, identity, signature, identitySignature), Bundle.Pq(last, other.pq.keys, identity, signature, identitySignature),
      Bundle.Pq(last, keys.drop(1), identity, signature, identitySignature), Bundle.Pq(last, keys, other.pq.identity, other.pq.signature, other.pq.identitySignature)) }
    for (pq in mixed) { assertThrows(IllegalStateException::class.java) { b.keys.start(A, a.keys.device, with(pq)) }; assertFalse(b.keys.hasSession(A, a.keys.device)) }
    val month = System.currentTimeMillis() + 31L * 86_400_000
    a.keys.refill(month); val new = a.bundle()
    assertNotEquals(good.signedId, new.signedId); assertNotEquals(good.pq.last.id, new.pq!!.last.id); assertEquals(good.preKeys.keys, new.preKeys.keys)
    // Початок зі старим набором ще відкривається, навіть без одноразового ключа ML-KEM
    val old = Bundle(good.signedId, good.signedKey, good.signature, good.identity, good.preKeys, good.pq)
    b.keys.start(A, a.keys.device, old); assertEquals("встиг", a.read(b, b.seal("встиг", a)))
    val before = a.store.pqKeys(Store.PqKind.KEM).size; assertEquals(31, before)
    a.keys.dropUsed(); a.keys.refill(month); assertEquals(32, a.bundle().pq!!.keys.size); assertEquals(100, a.bundle().preKeys.size)
  }

  @Test fun longMonologueAsksForAnswer() {
    val a = Side(A); val b = Side(B).meet(a); a.read(b, b.seal("0", a)); b.read(a, a.seal("0", b))
    val asked = (1..60).map { (a.open(b, b.seal("$it", a)) as Opened.Text).ratchet }
    assertNull(asked[50]); assertNotNull(asked.last())
  }
}
