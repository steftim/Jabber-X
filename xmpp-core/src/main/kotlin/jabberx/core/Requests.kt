package jabberx.core

import org.drinkless.tdlib.TdApi

// Запити, яких немає в TDLib. Надсилаються через той самий Client.send.

/** Вхід до облікового запису. Відповідь: Ok, або Error; код [ERROR_CERTIFICATE] означає недовірений сертифікат. */
class SignIn(
  @JvmField val jid: String,
  @JvmField val password: String,
  /** Порожньо: сервер шукається за SRV-записами домену. */
  @JvmField val host: String,
  @JvmField val port: Int,
  /** SHA-256 сертифіката, який користувач явно підтвердив, або порожній рядок. */
  @JvmField val trustedCertificate: String,
) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780001
  override fun toString() = "SignIn { jid = $jid }"

  companion object {
    /** У тексті помилки: відбиток SHA-256 сертифіката. */
    const val ERROR_CERTIFICATE = 495
  }
}

/** Відкрити чат за адресою; з [addToContacts] також додати до контактів і попросити підписку. Відповідь: Chat. */
class OpenJid(
  @JvmField val jid: String,
  @JvmField val name: String,
  @JvmField val addToContacts: Boolean,
) : TdApi.Function<TdApi.Chat>() {
  override fun getConstructor() = 0x6a780002
  override fun toString() = "OpenJid { }"
}

// Оновлення, якого немає в TDLib

/** Повідомлення доставлено на пристрій співрозмовника, але ще не обов'язково прочитано. */
class UpdateMessageDelivered(@JvmField val chatId: Long, @JvmField val messageId: Long) : TdApi.Update() {
  override fun getConstructor() = CONSTRUCTOR
  override fun toString() = "UpdateMessageDelivered { chatId = $chatId, messageId = $messageId }"

  companion object {
    const val CONSTRUCTOR = 0x6a780003
  }
}
