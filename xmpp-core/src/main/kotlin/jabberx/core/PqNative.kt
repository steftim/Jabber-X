package jabberx.core

import android.util.Log

/**
 * Протокол PQ-OMEMO2 із libsignal у виконанні monocles (див. xmpp-core/pq). Стану не має: змінені записи повертає.
 *
 * Кожна функція може кинути IllegalStateException. Перше слово тексту: duplicate, missing (немає власного ключа), session або invalid.
 * Опис аргументів і відповідей: pq/src/lib.rs.
 */
internal object PqNative {
  val isAvailable: Boolean by lazy {
    try {
      // Модульні тести виконуються на комп'ютері
      val local = System.getProperty("jabberx.pq")
      if (local != null) System.load(local) else System.loadLibrary("jabberx_pq")
      true
    } catch (e: Throwable) {
      Log.w("jabberx", "PQ-OMEMO2 недоступний", e)
      false
    }
  }

  @JvmStatic external fun identity(): Array<ByteArray>
  @JvmStatic external fun preKey(id: Int): Array<ByteArray>
  @JvmStatic external fun signedKey(own: ByteArray, id: Int, millis: Long): Array<ByteArray>
  @JvmStatic external fun kemKey(own: ByteArray, id: Int, millis: Long): Array<ByteArray>
  @JvmStatic external fun signBundle(own: ByteArray, pq: ByteArray, signedId: Int, signed: ByteArray, kemId: Int, kem: ByteArray, ids: IntArray, keys: Array<ByteArray>): Array<ByteArray>
  @JvmStatic external fun start(own: ByteArray, ownName: String, ownDevice: Int, name: String, device: Int, session: ByteArray?, parts: Array<ByteArray>,
    signedId: Int, preId: Int, kemId: Int, chosen: Int, ids: IntArray, keys: Array<ByteArray>, signatures: Array<ByteArray>): Array<ByteArray>
  @JvmStatic external fun encrypt(own: ByteArray, ownName: String, ownDevice: Int, name: String, device: Int, session: ByteArray, text: ByteArray): Array<ByteArray>
  @JvmStatic external fun inspect(message: ByteArray): Array<ByteArray>
  @JvmStatic external fun decrypt(own: ByteArray, ownName: String, ownDevice: Int, name: String, device: Int, session: ByteArray?, message: ByteArray, isFirst: Boolean,
    pre: ByteArray?, signed: ByteArray?, kem: ByteArray?): Array<ByteArray>
  @JvmStatic external fun signStart(own: ByteArray, pq: ByteArray, ownName: String, ownDevice: Int, names: Array<String>, devices: IntArray, messages: Array<ByteArray>): Array<ByteArray>
  @JvmStatic external fun checkStart(name: String, device: Int, key: ByteArray, pq: ByteArray, first: ByteArray, second: ByteArray, names: Array<String>, devices: IntArray, messages: Array<ByteArray>): Boolean
}
