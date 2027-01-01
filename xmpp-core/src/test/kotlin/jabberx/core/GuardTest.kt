package jabberx.core

import org.jivesoftware.smack.SmackException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class GuardTest {
  private val challenge = "r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF\$k0,s=W22ZaJ0SNY7soEsUEjb6gQ==,i=4096"
  private fun talk(password: String = "pencil") = ScramTalk(256, "user", password, Binding.NONE, "rOprNGfwEbeRWgbNEkqO")

  /** Приклад із RFC 7677. */
  @Test fun scramMatchesStandard() {
    val t = talk(); assertEquals("n,,n=user,r=rOprNGfwEbeRWgbNEkqO", t.first())
    assertEquals("c=biws,r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF\$k0,p=dHzbZapWIk4jUhN+Ute9ytag9zjfMHgsqmmiz7AndVQ=", t.answer(challenge))
    assertFalse(t.isVerified); assertNull(t.answer("v=6rriTRBi23WpRR/wtup+mMhUZUn/dB5nLTJRsjl95G4=")); assertTrue(t.isVerified)
  }

  @Test fun scramRejectsImpostors() {
    fun fails(block: () -> Unit) = assertThrows(SmackException.SmackSaslException::class.java, block)
    fails { talk().apply { answer(challenge) }.answer("v=AAAA") }
    fails { talk().answer(challenge.replace("rOpr", "xxxx")) }
    fails { talk().answer(challenge.replace("4096", "1")) }
    fails { talk().answer(challenge.replace("4096", "99999999")) }
    fails { talk().answer("m=x,$challenge") }
  }

  @Test fun bindingFollowsServer() {
    val plus = listOf("SCRAM-SHA-256", "SCRAM-SHA-256-PLUS"); val key = byteArrayOf(1); val hash = byteArrayOf(2)
    fun choose(rule: Guard.Rule, mechanisms: List<String>, types: List<String>, hasKey: Boolean = true) = Binding.choose(rule, mechanisms, types, { key.takeIf { hasKey } }, { hash }).let { it.header + it.data.joinToString() }
    val both = listOf("tls-server-end-point", "tls-exporter")
    assertEquals("p=tls-exporter,,1", choose(Guard.Rule.NEW, plus, both)); assertEquals("p=tls-server-end-point,,2", choose(Guard.Rule.TRY, plus, both, false))
    assertEquals("n,,", choose(Guard.Rule.NEW, plus, emptyList())); assertEquals("n,,", choose(Guard.Rule.OFF, plus, both))
    // Сервер дізнається, якщо хтось сховав від нас його прив'язку
    assertEquals("y,,", choose(Guard.Rule.NEW, listOf("SCRAM-SHA-1"), emptyList())); assertEquals("n,,", choose(Guard.Rule.TRY, listOf("SCRAM-SHA-1"), emptyList()))
  }

  @Test fun endPointIsCertificateHash() = Trust.letsEncrypt().forEach { assertEquals(if ("384" in it.sigAlgName) 48 else 32, Binding.endPoint(it)!!.size) }

  @Test fun guardIsRemembered() {
    for (rule in Guard.Rule.entries) for (scram in listOf(true, false)) assertEquals(Guard(scram, rule), Guard.parse(Guard(scram, rule).toString()))
    // Облікові записи, створені раніше
    assertEquals(Guard(false, Guard.Rule.TRY), Guard.parse(null))
  }
}
