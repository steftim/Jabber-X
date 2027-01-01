package jabberx.core

import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class TrustTest {
  /** Відбитки опубліковано на letsencrypt.org/certificates */
  @Test fun oldAndroidKnowsLetsEncrypt() {
    val prints = Trust.letsEncrypt().map { c -> c.verify(c.publicKey); MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString("") { "%02x".format(it) } }
    assertEquals(setOf("96bcec06264976f37460779acf28c5a7cfe8a3c0aae11a8ffcee05c0bddf08c6", "69729b8e15a86efc177a57afb7171dfc64add28c2fca8cf1507e34453ccb1470"), prints.toSet())
  }

  @Test fun codePointsOfReactions() {
    assertEquals(listOf(0x1F468, 0x200D, 0x1F4BB), Emojis.points("👨‍💻"))
    assertEquals(emptyList<Int>(), Emojis.points(""))
  }
}
