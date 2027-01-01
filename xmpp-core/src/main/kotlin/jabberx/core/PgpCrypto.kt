package jabberx.core

import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.KeyIdentifier
import org.bouncycastle.bcpg.PublicKeyPacket
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.bcpg.sig.Features
import org.bouncycastle.bcpg.sig.IntendedRecipientFingerprint
import org.bouncycastle.bcpg.sig.KeyFlags
import org.bouncycastle.bcpg.SignatureSubpacketTags
import org.bouncycastle.openpgp.*
import org.bouncycastle.openpgp.api.OpenPGPCertificate
import org.bouncycastle.openpgp.api.OpenPGPKey
import org.bouncycastle.openpgp.api.OpenPGPKeyReader
import org.bouncycastle.openpgp.api.bc.BcOpenPGPImplementation
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory
import org.bouncycastle.openpgp.operator.bc.*
import org.bouncycastle.util.Arrays
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Date

/**
 * OpenPGP без мережі й бази. Повідомлення мають формат, який читають GnuPG та OpenKeychain: ключі версії 4, AES-256 із перевіркою
 * цілісності. Придатність ключів (строк, відкликання, підписи підключів) вирішує Bouncy Castle.
 */
internal object PgpCrypto {
  class WrongPassphrase : Exception("Wrong passphrase")
  class Opened(val data: ByteArray, val signature: Signature, /** Відбиток ключа, який підписав, якщо він відомий. */ val signer: String)
  enum class Signature { NONE, UNKNOWN_KEY, GOOD, BAD }

  private const val MAX_TEXT = 4 * 1024 * 1024
  private const val SKEW_MILLIS = 7L * 24 * 3600 * 1000
  private val implementation = BcOpenPGPImplementation()
  private val reader get() = OpenPGPKeyReader(implementation)
  private val random = SecureRandom()

  fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
  fun fingerprint(c: OpenPGPCertificate) = hex(c.fingerprint)

  // Ключі

  /** Ed25519 для підпису, Curve25519 для шифрування: їх розуміють і старі програми. */
  fun generate(jid: String): OpenPGPKey {
    val now = Date()
    val primary = BcPGPKeyPair(PublicKeyPacket.VERSION_4, 22, ed25519(), now)
    val encryption = BcPGPKeyPair(PublicKeyPacket.VERSION_4, 18, PGPKdfParameters(HashAlgorithmTags.SHA256, SymmetricKeyAlgorithmTags.AES_128), x25519(), now)
    val hashed = PGPSignatureSubpacketGenerator().apply {
      setKeyFlags(true, KeyFlags.CERTIFY_OTHER or KeyFlags.SIGN_DATA)
      setPreferredSymmetricAlgorithms(false, intArrayOf(SymmetricKeyAlgorithmTags.AES_256, SymmetricKeyAlgorithmTags.AES_128))
      setPreferredHashAlgorithms(false, intArrayOf(HashAlgorithmTags.SHA512, HashAlgorithmTags.SHA256))
      setFeature(false, Features.FEATURE_MODIFICATION_DETECTION)
      setIssuerFingerprint(false, primary.publicKey)
    }
    val sub = PGPSignatureSubpacketGenerator().apply {
      setKeyFlags(true, KeyFlags.ENCRYPT_COMMS or KeyFlags.ENCRYPT_STORAGE)
      setIssuerFingerprint(false, primary.publicKey)
    }
    val sha1 = BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA1)
    val ring = PGPKeyRingGenerator(PGPSignature.POSITIVE_CERTIFICATION, primary, "xmpp:$jid", sha1, hashed.generate(), null,
      BcPGPContentSignerBuilder(primary.publicKey.algorithm, HashAlgorithmTags.SHA512), null)
    ring.addSubKey(encryption, sub.generate(), null)
    return OpenPGPKey(ring.generateSecretKeyRing(), implementation)
  }

  private fun ed25519() = org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator()
    .apply { init(org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters(random)) }.generateKeyPair()
  private fun x25519() = org.bouncycastle.crypto.generators.X25519KeyPairGenerator()
    .apply { init(org.bouncycastle.crypto.params.X25519KeyGenerationParameters(random)) }.generateKeyPair()

  fun key(data: ByteArray): OpenPGPKey = reader.parseKey(data)

  /** Чужа копія закритого ключа: пароль знімається, далі ключ охороняє сховище застосунку. */
  fun importKey(data: ByteArray, passphrase: String): OpenPGPKey {
    val key = try { reader.parseKey(data) } catch (e: Exception) { throw IllegalArgumentException("This is not a private OpenPGP key", e) }
    val open = try {
      PGPSecretKeyRing.copyWithNewPassword(key.pgpSecretKeyRing, decryptor(passphrase), null)
    } catch (_: PGPException) {
      throw WrongPassphrase()
    }
    val result = OpenPGPKey(open, implementation)
    require(signingKey(result) != null) { "This key can’t sign: it has expired or its private part is missing" }
    require(isUsable(result)) { "This key can’t be used for encryption: it has expired or has been revoked" }
    // Помилка краще зараз, ніж у першому повідомленні
    for (k in result.encryptionKeys) requireNotNull(result.pgpSecretKeyRing.getSecretKey(k.keyIdentifier)?.extractPrivateKey(null)) { "The private part of the encryption key is missing" }
    return result
  }

  fun exportKey(key: OpenPGPKey, passphrase: String): String {
    val sha1 = BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA1)
    val sha256 = BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA256)
    val encryptor = BcPBESecretKeyEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256, sha256, 0xE0).setSecureRandom(random).build(passphrase.toCharArray())
    // У ключах версії 4 контрольна сума закритої частини завжди SHA-1
    return armor(PGPSecretKeyRing(key.pgpSecretKeyRing.secretKeys.asSequence().map { PGPSecretKey.copyWithNewPassword(it, null, encryptor, sha1) }.toList()).encoded)
  }

  private fun decryptor(passphrase: String) =
    if (passphrase.isEmpty()) null else BcPBESecretKeyDecryptorBuilder(BcPGPDigestCalculatorProvider()).build(passphrase.toCharArray())

  /** Відкриті ключі з тексту чи файлу; закритих тут бути не може. */
  fun certificates(data: ByteArray): List<OpenPGPCertificate> = try {
    reader.parseKeysOrCertificates(data).map { if (it is OpenPGPKey) it.toCertificate() else it }
  } catch (_: Exception) {
    emptyList()
  }

  fun certificate(data: ByteArray): OpenPGPCertificate = reader.parseCertificate(data)

  /** Доповнює відоме новим: пізніша копія могла принести інший строк чи відкликання, а стара не мусить їх скасувати. */
  fun join(old: OpenPGPCertificate, new: OpenPGPCertificate): OpenPGPCertificate = OpenPGPCertificate.join(old, new)

  fun isUsable(c: OpenPGPCertificate) = c.encryptionKeys.isNotEmpty()
  fun publicText(c: OpenPGPCertificate) = armor((if (c is OpenPGPKey) c.toCertificate() else c).encoded)
  fun owners(c: OpenPGPCertificate): List<String> = c.validUserIds.map { it.userId }

  // Обгортка тексту

  fun armor(data: ByteArray): String = ByteArrayOutputStream().also { out ->
    ArmoredOutputStream.builder().clearHeaders().build(out).use { it.write(data) }
  }.toString("UTF-8")

  /** У станзах передається лише серединка: без рядків BEGIN і END та заголовків. */
  fun strip(armored: String) = armored.replace("\r", "").substringAfter("\n\n").substringBefore("\n-----END").trim()
  private fun unstrip(text: String, kind: String): InputStream {
    val body = text.trim().replace("\r", "")
    return PGPUtil.getDecoderStream((if (body.startsWith("-----BEGIN")) body else "-----BEGIN PGP $kind-----\n\n$body\n-----END PGP $kind-----\n").byteInputStream())
  }

  // Повідомлення

  private fun signingKey(key: OpenPGPKey): PGPSecretKey? = key.signingKeys.firstNotNullOfOrNull { k ->
    key.pgpSecretKeyRing.getSecretKey(k.keyIdentifier)?.takeIf { !it.isPrivateKeyEmpty }
  }

  /** Шифрує й підписує. Отримувачі вписуються в підпис: переслати його комусь іншому від нашого імені не вийде. */
  fun seal(data: ByteArray, to: List<OpenPGPCertificate>, own: OpenPGPKey): ByteArray {
    val out = ByteArrayOutputStream()
    val encryptor = PGPEncryptedDataGenerator(BcPGPDataEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256).setWithIntegrityPacket(true).setSecureRandom(random))
    val keys = (to + own).flatMap { it.encryptionKeys }.map { it.pgpPublicKey }.distinctBy { it.keyID }
    for (k in keys) encryptor.addMethod(BcPublicKeyKeyEncryptionMethodGenerator(k).setSecureRandom(random))
    val signer = signingKey(own)!!
    val signature = PGPSignatureGenerator(BcPGPContentSignerBuilder(signer.publicKey.algorithm, HashAlgorithmTags.SHA512), signer.publicKey)
    signature.init(PGPSignature.BINARY_DOCUMENT, signer.extractPrivateKey(null))
    signature.setHashedSubpackets(PGPSignatureSubpacketGenerator().apply {
      setSignatureCreationTime(false, Date())
      setIssuerFingerprint(false, signer.publicKey)
      for (c in to + own) addIntendedRecipientFingerprint(false, c.pgpPublicKeyRing.publicKey)
    }.generate())
    encryptor.open(out, ByteArray(1 shl 12)).use { sealed ->
      signature.generateOnePassVersion(false).encode(sealed)
      PGPLiteralDataGenerator().open(sealed, PGPLiteralData.BINARY, "", data.size.toLong(), Date(0)).use { it.write(data) }
      signature.update(data)
      signature.generate().encode(sealed)
    }
    return out.toByteArray()
  }

  fun sealText(text: String, to: List<OpenPGPCertificate>, own: OpenPGPKey) = strip(armor(seal(text.toByteArray(), to, own)))

  /** [known]: ключі, якими могли підписати. Виняток, якщо розшифрувати не вийшло. */
  fun openText(text: String, own: OpenPGPKey, known: List<OpenPGPCertificate>, referenceMillis: Long = 0L): Opened {
    val out = ByteArrayOutputStream()
    val (signature, signer) = open(unstrip(text, "MESSAGE"), out, own, known, MAX_TEXT.toLong(), referenceMillis)
    return Opened(out.toByteArray(), signature, signer)
  }

  fun open(input: InputStream, out: OutputStream, own: OpenPGPKey, known: List<OpenPGPCertificate>, limit: Long = Long.MAX_VALUE, referenceMillis: Long = 0L): Pair<Signature, String> {
    val list = objects(PGPUtil.getDecoderStream(input)).let { f -> generateSequence { f.nextObject() }.take(4).firstOrNull { it is PGPEncryptedDataList } as? PGPEncryptedDataList } ?: throw IOException("not encrypted")
    val methods = list.encryptedDataObjects.asSequence().filterIsInstance<PGPPublicKeyEncryptedData>().toList()
    val (method, secret) = methods.firstNotNullOfOrNull { m ->
      val id = m.keyIdentifier
      // Отримувача можна приховати: тоді пробуються всі наші ключі
      own.pgpSecretKeyRing.secretKeys.asSequence().filter { it.publicKey.isEncryptionKey && !it.isPrivateKeyEmpty && (id.isWildcard || it.keyIdentifier.matchesExplicit(id)) }
        .firstOrNull()?.let { m to it }
    } ?: throw IOException("encrypted for another key")
    if (!method.isIntegrityProtected && !method.isAEAD) throw IOException("no integrity protection")
    val clear = method.getDataStream(BcPublicKeyDataDecryptorFactory(secret.extractPrivateKey(null)))
    var result = Signature.NONE to ""
    var isRead = false
    var starts: PGPOnePassSignatureList? = null
    var factory = objects(clear)
    var step = 0
    val iterator = generateSequence {
      if (step++ > 16) throw IOException("too deep")
      factory.nextObject()
    }.iterator()
    var checks = emptyList<Pair<PGPOnePassSignature, OpenPGPCertificate>>()
    while (iterator.hasNext()) {
      when (val o = iterator.next()) {
        is PGPCompressedData -> factory = objects(o.dataStream)
        is PGPOnePassSignatureList -> {
          // Заголовок підпису дозволено лише один раз і до даних: інакше другий пакет перетер би BAD_SIGNATURE/DISTRUSTED (SEC-05)
          if (isRead || starts != null) throw IOException("unexpected signature header")
          starts = o
          result = Signature.UNKNOWN_KEY to ""
          checks = o.mapNotNull { s ->
            val c = known.firstOrNull { it.getKey(s.keyIdentifier) != null } ?: return@mapNotNull null
            s.init(BcPGPContentVerifierBuilderProvider(), c.getKey(KeyIdentifier(s.keyID)).pgpPublicKey)
            s to c
          }
        }
        is PGPLiteralData -> {
          if (isRead) throw IOException("unexpected data")
          isRead = true
          val buffer = ByteArray(64 * 1024)
          var total = 0L
          while (true) {
            val n = o.dataStream.read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) throw IOException("too large")
            for ((s, _) in checks) s.update(buffer, 0, n)
            out.write(buffer, 0, n)
          }
        }
        is PGPSignatureList -> {
          if (!isRead || starts == null) throw IOException("unexpected signature")
          for ((s, c) in checks) {
            val end = o.firstOrNull { it.keyID == s.keyID }
            val created = end?.creationTime?.time ?: Long.MIN_VALUE
            val isTimely = end != null && created <= System.currentTimeMillis() + SKEW_MILLIS &&
              (referenceMillis <= 0L || kotlin.math.abs(created - referenceMillis) <= SKEW_MILLIS)
            val isGood = isTimely && s.verify(end) && isFor(end, own) && c.getSigningKeys(end.creationTime).any { it.keyIdentifier.matchesExplicit(s.keyIdentifier) }
            result = (if (isGood) Signature.GOOD else Signature.BAD) to fingerprint(c)
            if (isGood) break
          }
        }
      }
    }
    if (!isRead) throw IOException("no data")
    if (starts != null && checks.isNotEmpty() && result.first == Signature.UNKNOWN_KEY) result = Signature.BAD to fingerprint(checks.first().second)
    if (!method.isAEAD && !method.verify()) throw IOException("damaged")
    return result
  }

  /** Чи адресовано підпис нам. Більшість програм отримувачів у підпис не вписує. */
  private fun isFor(s: PGPSignature, own: OpenPGPKey): Boolean {
    val to = s.hashedSubPackets?.getSubpackets(SignatureSubpacketTags.INTENDED_RECIPIENT_FINGERPRINT)?.map { (it as IntendedRecipientFingerprint).fingerprint }.orEmpty()
    return to.isEmpty() || to.any { f -> own.pgpPublicKeyRing.publicKeys.asSequence().any { Arrays.areEqual(it.fingerprint, f) } }
  }

  private fun objects(input: InputStream) = BcPGPObjectFactory(input)

  // Підпис присутності: так інші дізнаються, яким ключем нам писати

  fun sign(text: String, own: OpenPGPKey): String {
    val signer = signingKey(own)!!
    val s = PGPSignatureGenerator(BcPGPContentSignerBuilder(signer.publicKey.algorithm, HashAlgorithmTags.SHA512), signer.publicKey)
    s.init(PGPSignature.BINARY_DOCUMENT, signer.extractPrivateKey(null))
    s.setHashedSubpackets(PGPSignatureSubpacketGenerator().apply { setSignatureCreationTime(false, Date()); setIssuerFingerprint(false, signer.publicKey) }.generate())
    s.update(text.toByteArray())
    return strip(armor(s.generate().encoded))
  }

  /** Номер ключа з підпису присутності (шістнадцятковий) і чи справжній підпис; null, якщо це не підпис. Без самого ключа перевірити його не можна. */
  fun signer(signed: String, text: String, known: List<OpenPGPCertificate>): Pair<String, Signature>? = try {
    val s = (BcPGPObjectFactory(unstrip(signed, "SIGNATURE")).nextObject() as? PGPSignatureList)?.firstOrNull()
    if (s == null) null else {
      val c = known.firstOrNull { it.getKey(KeyIdentifier(s.keyID)) != null }
      "%016x".format(s.keyID) to if (c == null) Signature.UNKNOWN_KEY else {
        s.init(BcPGPContentVerifierBuilderProvider(), c.getKey(KeyIdentifier(s.keyID)).pgpPublicKey)
        // Канонічний текстовий підпис відрізняється лише кінцями рядків
        s.update((if (s.signatureType == PGPSignature.CANONICAL_TEXT_DOCUMENT) text.replace("\r\n", "\n").replace("\n", "\r\n") else text).toByteArray())
        if (s.verify()) Signature.GOOD else Signature.BAD
      }
    }
  } catch (_: Exception) {
    null
  }
}
