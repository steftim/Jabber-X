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
  /** Людина погодилась увійти без прив'язки до з'єднання після [ERROR_BINDING]. */
  @JvmField val allowsUnbound: Boolean = false,
) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780001
  override fun toString() = "SignIn { jid = $jid }"

  companion object {
    /** У тексті помилки: відбиток SHA-256 сертифіката. */
    const val ERROR_CERTIFICATE = 495
    /** Сервер удруге відхилив той самий пароль, і причиною може бути посередник у з'єднанні. */
    const val ERROR_BINDING = 496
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

/** У чаті ввімкнено або вимкнено шифрування. */
class UpdateChatEncryption(@JvmField val chatId: Long, /** [ChatEncryption.OFF], OMEMO або POST_QUANTUM. */ @JvmField val mode: Int) : TdApi.Update() {
  val isEncrypted get() = mode > ChatEncryption.OFF
  override fun getConstructor() = CONSTRUCTOR
  override fun toString() = "UpdateChatEncryption { chatId = $chatId, mode = $mode }"

  companion object {
    const val CONSTRUCTOR = 0x6a780004
  }
}

// Шифрування й приватність

/** Стан шифрування чату разом із ключами його учасників; [chatId] 0: лише власні пристрої. */
class GetChatEncryption(@JvmField val chatId: Long) : TdApi.Function<ChatEncryption>() {
  override fun getConstructor() = 0x6a780005
  override fun toString() = "GetChatEncryption { chatId = $chatId }"
}

class ChatEncryption(
  /** Як шифруватимуться нові повідомлення. */
  @JvmField val mode: Int,
  /** Чому шифрувати не вийде; порожньо: перешкод немає. */
  @JvmField val problem: String,
  @JvmField val keys: Array<EncryptionKey>,
  /** Пристрій уміє постквантове шифрування. */
  @JvmField val hasPostQuantum: Boolean,
) : TdApi.Object() {
  override fun getConstructor() = 0x6a780006
  override fun toString() = "ChatEncryption { mode = $mode, keys = ${keys.size} }"

  companion object {
    const val OFF = Omemo.OFF
    const val OMEMO = Omemo.ON
    const val POST_QUANTUM = Omemo.PQ
    const val OPENPGP = Omemo.PGP
  }
}

class EncryptionKey(
  @JvmField val jid: String, @JvmField val name: String, @JvmField val device: Int,
  /** Порожній, доки з пристроєм не було сеансу. */
  @JvmField val fingerprint: String,
  @JvmField val trust: KeyTrust,
  /** Ключ цього самого пристрою. */
  @JvmField val isCurrent: Boolean,
  /** Пристрій самого користувача. */
  @JvmField val isOwn: Boolean,
  /** Вид шифрування, як у [ChatEncryption.mode]. */
  @JvmField val mode: Int,
)

/** Чи довіряти новим ключам. [isSending]: повідомлення вже чекає на рішення; відмовитися від надсилання: [SkipNewKeys]. */
class UpdateNewKeys(@JvmField val chatId: Long, @JvmField val keys: Array<EncryptionKey>, @JvmField val isSending: Boolean) : TdApi.Update() {
  override fun getConstructor() = CONSTRUCTOR
  override fun toString() = "UpdateNewKeys { chatId = $chatId, keys = ${keys.size}, isSending = $isSending }"
  companion object { const val CONSTRUCTOR = 0x6a78000e }
}

/** Людина відклала рішення: повідомлення, що чекали на нього, не надсилаються. */
class SkipNewKeys(@JvmField val chatId: Long) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a78000f
  override fun toString() = "SkipNewKeys { chatId = $chatId }"
}

/** Повідомлення не надіслано: у співрозмовника немає ключів. Надіслати їх відкрито: [SendUnencrypted]. */
class UpdateCannotEncrypt(@JvmField val chatId: Long, @JvmField val reason: String) : TdApi.Update() {
  override fun getConstructor() = CONSTRUCTOR
  override fun toString() = "UpdateCannotEncrypt { chatId = $chatId }"
  companion object { const val CONSTRUCTOR = 0x6a780010 }
}

/** Вимикає шифрування чату й надсилає те, що через нього не пішло. Відповідь: нові повідомлення, як у [TdApi.ResendMessages]. */
class SendUnencrypted(@JvmField val chatId: Long) : TdApi.Function<TdApi.Messages>() {
  override fun getConstructor() = 0x6a780011
  override fun toString() = "SendUnencrypted { chatId = $chatId }"
}

class SetChatEncryption(@JvmField val chatId: Long, /** Те саме, що в [ChatEncryption.mode]. */ @JvmField val mode: Int) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780007
  override fun toString() = "SetChatEncryption { chatId = $chatId, mode = $mode }"
}

class SetKeyTrust(@JvmField val jid: String, @JvmField val device: Int, @JvmField val mode: Int, @JvmField val trust: KeyTrust) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780008
  override fun toString() = "SetKeyTrust { device = $device, trust = $trust }"
}

/** Прибирає старий власний пристрій зі списку, щоб для нього більше не шифрували. */
class RemoveOwnKey(@JvmField val device: Int, @JvmField val mode: Int) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780009
  override fun toString() = "RemoveOwnKey { device = $device }"
}

class GetXmppSettings : TdApi.Function<XmppSettings>() {
  override fun getConstructor() = 0x6a78000a
  override fun toString() = "GetXmppSettings { }"
}

class XmppSettings(@JvmField val encryptByDefault: Boolean, /** Аватар видно не лише контактам. */ @JvmField val isAvatarOpen: Boolean,
  /** Контакти без повідомлень теж є в списку чатів. */ @JvmField val showsContacts: Boolean,
  /** Спосіб останнього входу; порожньо: ще невідомий. */ @JvmField val signInMethod: String,
  /** Сервер не бачить пароля, і вимагатиметься те саме надалі. */ @JvmField val isSignInProtected: Boolean,
  /** Захист зник, і застосунок чекає на рішення: [AllowUnprotectedSignIn]. */ @JvmField val isProtectionLost: Boolean,
  /** Лишаються копії того, що співрозмовники видаляють і виправляють. */ @JvmField val keepsMessages: Boolean = false) : TdApi.Object() {
  override fun getConstructor() = 0x6a78000b
  override fun toString() = "XmppSettings { encryptByDefault = $encryptByDefault, isAvatarOpen = $isAvatarOpen }"
}

/** Змінює пароль облікового запису на сервері (XEP-0077). */
class ChangePassword(@JvmField val current: String, @JvmField val new: String) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a78001f
  override fun toString() = "ChangePassword { }"
}

/** Увійти, навіть якщо захисту, який був раніше, більше немає. */
class AllowUnprotectedSignIn : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a78001e
  override fun toString() = "AllowUnprotectedSignIn { }"
}

class SetEncryptByDefault(@JvmField val isEnabled: Boolean) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a78000c
  override fun toString() = "SetEncryptByDefault { isEnabled = $isEnabled }"
}

class SetAvatarOpen(@JvmField val isOpen: Boolean) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a78000d
  override fun toString() = "SetAvatarOpen { isOpen = $isOpen }"
}

/** Контакти без повідомлень у списку чатів. Нові контакти теж з'являтимуться самі. */
class SetShowContacts(@JvmField val isEnabled: Boolean) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780018
  override fun toString() = "SetShowContacts { isEnabled = $isEnabled }"
}

/** Після входу є контакти, яких немає в списку чатів, і людину про це ще не питали. Відповідь: [SetShowContacts]. */
class UpdateContactsFound(@JvmField val count: Int) : TdApi.Update() {
  override fun getConstructor() = CONSTRUCTOR
  override fun toString() = "UpdateContactsFound { count = $count }"
  companion object { const val CONSTRUCTOR = 0x6a780019 }
}

// Канали

/** Створює канал: кімнату, де пишуть лише автори. Відповідь: Chat. */
class CreateChannel(
  @JvmField val title: String,
  @JvmField val description: String,
  /** Канал видно в каталозі сервера. */
  @JvmField val isListed: Boolean,
  /** Замість кімнати створити стрічку новин (XEP-0472). */
  @JvmField val isFeed: Boolean = false,
) : TdApi.Function<TdApi.Chat>() {
  override fun getConstructor() = 0x6a78001d
  override fun toString() = "CreateChannel { isListed = $isListed, isFeed = $isFeed }"
}

// Копії видаленого й виправленого

/** Вмикає копії; вимкнення стирає вже зібрані. */
class SetKeepMessages(@JvmField val isEnabled: Boolean) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780025
  override fun toString() = "SetKeepMessages { isEnabled = $isEnabled }"
}

/** Копії від найновішої. 0: з усіх чатів, усіх повідомлень. */
class GetKeptMessages(@JvmField val chatId: Long, @JvmField val messageId: Long) : TdApi.Function<KeptMessages>() {
  override fun getConstructor() = 0x6a780026
  override fun toString() = "GetKeptMessages { chatId = $chatId, messageId = $messageId }"
}

class KeptMessages(@JvmField val messages: Array<KeptMessage>) : TdApi.Object() {
  override fun getConstructor() = 0x6a780027
  override fun toString() = "KeptMessages { count = ${messages.size} }"
}

class KeptMessage(@JvmField val id: Int, @JvmField val chatId: Long, @JvmField val messageId: Long, @JvmField val chat: String, @JvmField val sender: String,
  /** Для файла його назва. */
  @JvmField val text: String,
  /** Файл на пристрої або порожньо. */
  @JvmField val path: String, @JvmField val mime: String,
  @JvmField val isDeleted: Boolean,
  /** Коли видалено або виправлено. */
  @JvmField val changeDate: Int) : TdApi.Object() {
  override fun getConstructor() = 0x6a780028
  override fun toString() = "KeptMessage { chatId = $chatId, messageId = $messageId, isDeleted = $isDeleted }"
}

/** Стирає одну копію. */
class ForgetKeptMessages(@JvmField val id: Int) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780029
  override fun toString() = "ForgetKeptMessages { id = $id }"
}

// Резервна копія

/**
 * Бере історію й ключі OMEMO з файла `.ceb` (Conversations, monocles, JabberX). Ключами лише читають: пристроєм, з якого
 * зроблено копію, JabberX не стає.
 */
class ImportBackup(@JvmField val path: String, @JvmField val passphrase: String) : TdApi.Function<BackupResult>() {
  override fun getConstructor() = 0x6a78001a
  override fun toString() = "ImportBackup { }"
  companion object {
    /** Код помилки: пароль неправильний. */
    const val ERROR_PASSPHRASE = 412
  }
}

/** Записує історію й ключі OMEMO цього пристрою у файл [path]. */
class ExportBackup(@JvmField val path: String, @JvmField val passphrase: String,
  /** Інакше копію прочитають лише JabberX і monocles, зате в ній є й ключі PQ-OMEMO2 та OpenPGP. */
  @JvmField val isForConversations: Boolean = false) : TdApi.Function<BackupResult>() {
  override fun getConstructor() = 0x6a78001b
  override fun toString() = "ExportBackup { }"
}

/** Розклад копій; відповідь: [BackupSchedule]. */
class GetBackupSchedule : TdApi.Function<BackupSchedule>() {
  override fun getConstructor() = 0x6a780020
  override fun toString() = "GetBackupSchedule { }"
}

class BackupSchedule(
  /** Раз на скільки днів робити копію; 0: не робити. */
  @JvmField val days: Int,
  /** Тека, яку вибрала людина (URI). */
  @JvmField val folder: String,
  /** Коли вдалася остання копія, у секундах; 0: ще жодної. */
  @JvmField val savedDate: Int,
  /** Чому не вдалася наступна після неї. */
  @JvmField val error: String,
  /** Збережені копії від найдавнішої (URI). */
  @JvmField val copies: Array<String>,
) : TdApi.Object() {
  override fun getConstructor() = 0x6a780021
  override fun toString() = "BackupSchedule { days = $days, savedDate = $savedDate, copies = ${copies.size} }"
}

/** Вмикає копії за розкладом. Порожні [folder] і [passphrase] лишають попередні, а [days] = 0 забуває все. */
class SetBackupSchedule(@JvmField val days: Int, @JvmField val folder: String, @JvmField val passphrase: String) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780022
  override fun toString() = "SetBackupSchedule { days = $days }"
}

/** Те саме, що [ExportBackup], з паролем із розкладу. */
class SaveScheduledBackup(@JvmField val path: String) : TdApi.Function<BackupResult>() {
  override fun getConstructor() = 0x6a780023
  override fun toString() = "SaveScheduledBackup { }"
}

/** Чим скінчилася копія за розкладом. [error]: порожньо, якщо вдалася. */
class SetBackupResult(@JvmField val error: String, @JvmField val copies: Array<String>) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780024
  override fun toString() = "SetBackupResult { copies = ${copies.size} }"
}

class BackupResult(
  /** Скільки повідомлень записано у файл, а під час читання: скільки додано або відкрито. */
  @JvmField val messages: Int,
  @JvmField val hasKeys: Boolean,
  /** Скільки груп пропущено, бо в JabberX їх немає. */
  @JvmField val missingGroups: Int,
  /** Скільки вкладень відновлено з копії. */
  @JvmField val files: Int = 0,
) : TdApi.Object() {
  override fun getConstructor() = 0x6a78001c
  override fun toString() = "BackupResult { messages = $messages, hasKeys = $hasKeys, missingGroups = $missingGroups, files = $files }"
}

// OpenPGP

/** Створює власний ключ OpenPGP. Якщо він уже є, відповіддю буде помилка. */
class CreatePgpKey : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780012
  override fun toString() = "CreatePgpKey { }"
}

/** Бере власний закритий ключ з іншої програми. */
class ImportPgpKey(@JvmField val data: ByteArray, @JvmField val passphrase: String) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780013
  override fun toString() = "ImportPgpKey { }"
  companion object {
    /** Код помилки: пароль ключа неправильний або його не вказано. */
    const val ERROR_PASSPHRASE = 412
  }
}

/** Власний ключ текстом. З паролем: закритий, захищений цим паролем; без нього: лише відкрита частина. */
class ExportPgpKey(@JvmField val passphrase: String) : TdApi.Function<TdApi.Text>() {
  override fun getConstructor() = 0x6a780014
  override fun toString() = "ExportPgpKey { isPrivate = ${passphrase.isNotEmpty()} }"
}

class DeletePgpKey : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780015
  override fun toString() = "DeletePgpKey { }"
}

/** Додає відкритий ключ співрозмовника. Довіряти йому чи ні, вирішується окремо: [SetKeyTrust]. */
class AddPgpKey(@JvmField val chatId: Long, @JvmField val data: ByteArray) : TdApi.Function<TdApi.Ok>() {
  override fun getConstructor() = 0x6a780016
  override fun toString() = "AddPgpKey { chatId = $chatId }"
}

/** Надсилає в чат власний відкритий ключ. Відповідь: надіслане повідомлення. */
class SendPgpKey(@JvmField val chatId: Long) : TdApi.Function<TdApi.Messages>() {
  override fun getConstructor() = 0x6a780017
  override fun toString() = "SendPgpKey { chatId = $chatId }"
}
