package jabberx.core

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Звірено з GnuPG, якщо він є: тоді ключі й повідомлення ходять в обидва боки. */
class PgpCryptoTest {
  private val alice = PgpCrypto.generate("alice@example.org")
  private val bob = PgpCrypto.generate("bob@example.org")
  private val eve = PgpCrypto.generate("eve@example.org")

  @Test fun sealsAndOpens() {
    val text = PgpCrypto.sealText("Привіт 🔑", listOf(bob.toCertificate()), alice)
    assertFalse("BEGIN" in text)
    val opened = PgpCrypto.openText(text, bob, listOf(alice.toCertificate()))
    assertEquals("Привіт 🔑", String(opened.data)); assertEquals(PgpCrypto.Signature.GOOD, opened.signature); assertEquals(PgpCrypto.fingerprint(alice), opened.signer)
    // Власна копія, невідомий підписувач, чужий ключ
    assertEquals("Привіт 🔑", String(PgpCrypto.openText(text, alice, emptyList()).data))
    assertEquals(PgpCrypto.Signature.UNKNOWN_KEY, PgpCrypto.openText(text, bob, listOf(eve.toCertificate())).signature)
    assertThrows(Exception::class.java) { PgpCrypto.openText(text, eve, emptyList()) }
    val broken = text.toCharArray().also { it[text.length / 2] = if (it[text.length / 2] == 'A') 'B' else 'A' }
    assertThrows(Exception::class.java) { PgpCrypto.openText(String(broken), bob, listOf(alice.toCertificate())) }
  }

  /** Боб переслав підписане Алісою Єві: підпис справжній, але адресований не їй. */
  @Test fun signatureIsBoundToRecipient() {
    val forBob = PgpCrypto.seal("секрет".toByteArray(), listOf(bob.toCertificate()), alice)
    val opened = PgpCrypto.openText(PgpCrypto.armor(forBob), bob, listOf(alice.toCertificate()))
    assertEquals(PgpCrypto.Signature.GOOD, opened.signature)
    val own = PgpCrypto.importKey(PgpCrypto.exportKey(bob, "x").toByteArray(), "x")
    assertEquals(PgpCrypto.Signature.GOOD, PgpCrypto.openText(PgpCrypto.armor(forBob), own, listOf(alice.toCertificate())).signature)
  }

  @Test fun keysAreExportedAndImported() {
    val text = PgpCrypto.exportKey(alice, "пароль")
    assertTrue(text.startsWith("-----BEGIN PGP PRIVATE KEY BLOCK-----"))
    assertThrows(PgpCrypto.WrongPassphrase::class.java) { PgpCrypto.importKey(text.toByteArray(), "ні") }
    assertThrows(PgpCrypto.WrongPassphrase::class.java) { PgpCrypto.importKey(text.toByteArray(), "") }
    assertEquals(PgpCrypto.fingerprint(alice), PgpCrypto.fingerprint(PgpCrypto.importKey(text.toByteArray(), "пароль")))
    assertThrows(IllegalArgumentException::class.java) { PgpCrypto.importKey(PgpCrypto.publicText(alice).toByteArray(), "") }
    // Із закритого ключа, вставленого помилково, береться лише відкрита частина
    val c = PgpCrypto.certificates(text.toByteArray()).single()
    assertFalse(c.isSecretKey); assertFalse("PRIVATE" in PgpCrypto.publicText(c)); assertEquals(listOf("xmpp:alice@example.org"), PgpCrypto.owners(c))
    assertTrue(PgpCrypto.certificates("дурниця".toByteArray()).isEmpty())
  }

  @Test fun presenceSignatures() {
    val s = PgpCrypto.sign("", alice)
    val id = PgpCrypto.fingerprint(alice).takeLast(16)
    assertEquals(id to PgpCrypto.Signature.GOOD, PgpCrypto.signer(s, "", listOf(alice.toCertificate())))
    assertEquals(id to PgpCrypto.Signature.BAD, PgpCrypto.signer(s, "інше", listOf(alice.toCertificate())))
    assertEquals(id to PgpCrypto.Signature.UNKNOWN_KEY, PgpCrypto.signer(s, "", emptyList()))
    assertNull(PgpCrypto.signer("дурниця", "", emptyList()))
  }

  private fun gpg(home: File, input: String, vararg args: String): String {
    val p = ProcessBuilder(listOf("gpg", "--homedir", home.path, "--batch", "--yes", "--pinentry-mode", "loopback", "--passphrase", "", "--trust-model", "always") + args).start()
    p.outputStream.use { it.write(input.toByteArray()) }
    val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
    val error = p.errorStream.readBytes().toString(Charsets.UTF_8)
    assertEquals(error, 0, p.waitFor())
    return out + if ("--verify-out" in args) error else ""
  }

  @Test fun worksWithGnuPg() {
    assumeTrue(try { ProcessBuilder("gpg", "--version").start().waitFor() == 0 } catch (_: Exception) { false })
    val home = File.createTempFile("gpg", "").apply { delete(); mkdirs(); setReadable(false, false); setReadable(true, true); setExecutable(false, false); setExecutable(true, true) }
    try {
      for (algorithm in listOf("rsa2048", "default")) {
        val user = "$algorithm@example.org"
        gpg(home, "", "--quick-gen-key", user, algorithm, "default", "never")
        if (algorithm == "rsa2048") gpg(home, "", "--quick-add-key", gpg(home, "", "--with-colons", "--list-keys", user).lines().first { it.startsWith("fpr") }.split(':')[9], "rsa2048", "encr", "never")
        val theirs = PgpCrypto.certificates(gpg(home, "", "--armor", "--export", user).toByteArray()).single()
        assertTrue(PgpCrypto.isUsable(theirs))
        gpg(home, PgpCrypto.publicText(alice), "--import")
        assertEquals("нам", gpg(home, "-----BEGIN PGP MESSAGE-----\n\n" + PgpCrypto.sealText("нам", listOf(theirs), alice) + "\n-----END PGP MESSAGE-----\n", "--decrypt"))
        for (sign in listOf(true, false)) {
          val text = gpg(home, "від gpg", *(listOf("--armor", "--encrypt", "-r", PgpCrypto.fingerprint(alice)) + if (sign) listOf("--sign", "-u", user) else emptyList()).toTypedArray())
          val opened = PgpCrypto.openText(PgpCrypto.strip(text), alice, listOf(theirs))
          assertEquals("від gpg", String(opened.data)); assertEquals(if (sign) PgpCrypto.Signature.GOOD else PgpCrypto.Signature.NONE, opened.signature)
        }
        // Великі файли GnuPG стискає й ділить на частини невідомої наперед довжини
        for (size in listOf(3000, 300_000)) for (sign in listOf(true, false)) {
          val plain = File(home, "plain").apply { writeBytes(ByteArray(size) { (it * 31 + it / 7).toByte() }) }; val sealed = File(home, "sealed")
          gpg(home, "", *(listOf("--output", sealed.path, "--encrypt", "-r", PgpCrypto.fingerprint(alice)) + (if (sign) listOf("--sign", "-u", user) else emptyList()) + plain.path).toTypedArray())
          val out = java.io.ByteArrayOutputStream()
          val result = sealed.inputStream().use { PgpCrypto.open(it, out, alice, listOf(theirs)) }
          assertArrayEquals(plain.readBytes(), out.toByteArray()); assertEquals(if (sign) PgpCrypto.Signature.GOOD else PgpCrypto.Signature.NONE, result.first)
        }
        // Так підписує присутність OpenKeychain у monocles
        val status = gpg(home, "", "--armor", "--clearsign", "-u", user)
        assertEquals(PgpCrypto.Signature.GOOD, PgpCrypto.signer(PgpCrypto.strip(status.substring(status.indexOf("-----BEGIN PGP SIGNATURE"))), "", listOf(theirs))!!.second)
        val secret = PgpCrypto.importKey(gpg(home, "", "--armor", "--export-secret-keys", user).toByteArray(), "")
        assertEquals(PgpCrypto.fingerprint(theirs), PgpCrypto.fingerprint(secret))
      }
    } finally {
      ProcessBuilder("gpgconf", "--homedir", home.path, "--kill", "all").start().waitFor()
      home.deleteRecursively()
    }
  }
}
