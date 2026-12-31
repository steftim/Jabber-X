package jabberx.core

import org.jivesoftware.smack.packet.Message

/** Ключі та сеанси одного виду шифрування: сам криптографічний протокол, без мережі. */
internal interface KeyRing {
  /** Номер власного пристрою. */
  val device: Int
  val publicKey: ByteArray
  val ownFingerprint: String
  /** Порожній, якщо ключів пристрою ще не бачили. */
  fun fingerprint(d: DeviceRow): String

  /** Доповнює запас одноразових ключів і час від часу змінює підписані. */
  fun refill(now: Long = System.currentTimeMillis())
  fun bundle(): Bundle
  fun hasUsed(): Boolean
  fun dropUsed()

  fun hasSession(jid: String, device: Int): Boolean
  /** Починає новий сеанс; виняток, якщо ключі пошкоджені або підпис хибний. */
  fun start(jid: String, device: Int, b: Bundle)
  /** Шифрує для пристроїв, з якими вже є сеанси; null замість повідомлення лише підтверджує сеанс. [address]: куди воно йде, людина або кімната. */
  fun seal(o: Outgoing?, address: String, to: List<Pair<String, Int>>): Sealed
  /** [address]: куди повідомлення надіслали, [millis]: коли. */
  fun open(jid: String, address: String, s: Sealed, millis: Long): Opened
}

internal sealed interface Opened {
  /** [message]: у PQ-OMEMO2 замість самого тексту зашифровано все. [ratchet]: якщо не null, на цей ключ слід відповісти, щоб сеанс оновився. */
  class Text(val text: String, val message: Message? = null, val signer: String = "", val ratchet: ByteArray? = null) : Opened
  /** Службове повідомлення сеансу. */
  object Empty : Opened
  object Duplicate : Opened
  /** [isBroken]: сеанс зіпсовано, його варто почати заново. */
  class Unreadable(val isBroken: Boolean, val reason: String) : Opened
}
