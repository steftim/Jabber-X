package jabberx.core

class RosterItem(val jid: String, val name: String, val subscribed: Boolean)

class Credentials(
  val jid: String, val password: String, val host: String, val port: Int, val certificate: String, val resource: String,
  val guard: Guard = Guard(),
)

sealed interface ConnectFailure {
  /** Сервер відхилив ім'я або пароль: повторювати немає сенсу. */
  object BadCredentials : ConnectFailure
  class UntrustedCertificate(val sha256: String) : ConnectFailure
  /** Раніше сервер умів захистити вхід, а тепер ні: можливо, хтось стоїть посередині. */
  object Unprotected : ConnectFailure
  /** Вхід із прив'язкою до з'єднання відхилено: або хибний пароль, або посередник. */
  object BindingRefused : ConnectFailure
  class Other(val message: String) : ConnectFailure
}

/** Одна станза: повідомлення з текстом або лише позначка доставки чи прочитання. */
data class ChatMessage(
  /** Співрозмовник, незалежно від напрямку. */
  val peer: String,
  /** Надіслано нами, зокрема з іншого пристрою. */
  val outgoing: Boolean,
  val stanzaId: String,
  /** Номер в архіві сервера (XEP-0313) або порожньо. */
  val archiveId: String,
  val body: String,
  val millis: Long,
  /** Надійшло не одразу: з архіву або з накопичених сервером. */
  val delayed: Boolean = false,
  val wantsReceipt: Boolean = false,
  val markable: Boolean = false,
  /** Співрозмовник отримав повідомлення з цим stanzaId. */
  val deliveredId: String = "",
  /** Прочитано все до повідомлення з цим stanzaId включно. */
  val displayedId: String = "",
  /** Повідомлення кімнати: [peer] є її адресою, а [outgoing] завжди false, бо автора визначає ядро. */
  val isRoom: Boolean = false,
  /** Автор у кімнаті. */
  val nick: String = "",
  /** Справжня адреса автора, якщо кімната її показує. */
  val author: String = "",
  val attachment: Attachment? = null,
  /** На яке повідомлення це відповідь. */
  val reply: Reply? = null,
  /** Номер повідомлення, новий текст якого тут. */
  val replaces: String = "",
  /** Номер повідомлення, яке слід прибрати. */
  val retracts: String = "",
  /** Прибирає не автор, а модератор: діє лише від самої кімнати. */
  val isModerated: Boolean = false,
  val reactsTo: String = "",
  /** Усі реакції автора на [reactsTo]; порожньо: реакції знято. */
  val reactions: List<String> = emptyList(),
  /** Незмінний номер учасника (XEP-0421): нік може перейти до іншої людини. */
  val occupant: String = "",
  /** Відправник просить не тлумачити розмітку. */
  val isPlain: Boolean = false,
  /** Зашифрований вміст; [body] тоді порожній, доки його не відкрито. */
  val sealed: Sealed? = null,
  /** Частина тексту, додана для клієнтів без підтримки відповідей: у зашифрованому тексті її видно лише після відкриття. */
  val quoteRange: IntRange? = null,
  /** Ключ особистості пристрою, який зашифрував повідомлення (PQ-OMEMO2), або відбиток ключа, яким його підписано (OpenPGP). */
  val signer: String = "",
  /** Домовленість про дзвінок, а не повідомлення. */
  val call: CallSignal? = null,
  /** Повідомлення з резервної копії: чим воно було зашифроване. */
  val imported: Int? = null,
) {
  /** Одне зі значень Omemo: OFF, ON, PQ або PGP. */
  val encryption get() = sealed?.scheme?.mode ?: imported ?: Omemo.OFF
  val isAction get() = replaces.isNotEmpty() || retracts.isNotEmpty() || reactsTo.isNotEmpty()
}

/** Відповідь на повідомлення [id] автора [to]. [quote]: його текст або вибрана частина. */
data class Reply(val id: String, val to: String, val quote: String)

/** Те, що надсилається: текст або дія над старішим повідомленням. Номери такі самі, як у [ChatMessage]. */
data class Outgoing(
  val to: String, val stanzaId: String, val isRoom: Boolean, val body: String = "", val attachment: Attachment? = null,
  val reply: Reply? = null, val replaces: String = "", val retracts: String = "",
  val reactsTo: String = "", val reactions: List<String> = emptyList(),
  /** Замість [body] надсилається це. */
  val sealed: Sealed? = null,
  /** Позначки доставки й прочитання; окремо від [Transport.sendDelivered] передаються лише зашифрованими. */
  val deliveredId: String = "", val displayedId: String = "",
  /** У групі: просить учасників повідомити про прочитання. */
  val wantsMarks: Boolean = false,
) {
  val isMark get() = deliveredId.isNotEmpty() || displayedId.isNotEmpty()
}

/** Вид шифрування. Ключі, сеанси й номери пристроїв у кожного свої. [mode]: число, яким він позначається в базі. */
enum class Scheme(val mode: Int) {
  /** OMEMO, яким користуються Conversations та більшість інших (XEP-0384 версії 0.3). */
  OMEMO(1),
  /** PQ-OMEMO2 із monocles: стійкий до квантових комп'ютерів і шифрує також усе, що супроводжує текст. */
  PQ(2),
  /** OpenPGP (XEP-0027): шифрує лише текст, ключі спільні для всіх пристроїв людини. */
  PGP(3),
}

/** Зашифроване повідомлення: спільний ключ, закритий окремо для кожного пристрою. */
class Sealed(val device: Int, val keys: List<Key>, val iv: ByteArray, val payload: ByteArray?, /** Лише для PQ-OMEMO2. */ val pq: Pq? = null,
  /** Лише налагоджує сеанс, показувати нічого. У прийнятих PQ-OMEMO2 це видно тільки після відкриття. */
  val isService: Boolean = payload == null,
  /** OpenPGP: усе повідомлення в [payload], пристроїв і ключів тут немає. */
  val isPgp: Boolean = false) {
  /** [jid]: чий це пристрій; у звичайному OMEMO не передається. */
  class Key(val device: Int, val isPreKey: Boolean, val data: ByteArray, val jid: String = "")
  class Pq(val commit: ByteArray?, val auth: Auth?)
  /** Підпис початку сеансу обома ключами особистості. */
  class Auth(val key: ByteArray, val signature: ByteArray, val identitySignature: ByteArray)

  val scheme get() = if (isPgp) Scheme.PGP else if (pq == null) Scheme.OMEMO else Scheme.PQ
}

/** Відкриті ключі пристрою, з яких починається сеанс. */
class Bundle(val signedId: Int, val signedKey: ByteArray, val signature: ByteArray, val identity: ByteArray, val preKeys: Map<Int, ByteArray>, val pq: Pq? = null) {
  class KemKey(val id: Int, val key: ByteArray, val signature: ByteArray)
  /** [last]: ключ ML-KEM, який діє, коли одноразові [keys] вичерпано. Підписи охоплюють увесь набір. */
  class Pq(val last: KemKey, val keys: List<KemKey>, val identity: ByteArray, val signature: ByteArray, val identitySignature: ByteArray)
}

/** Становище в кімнаті, від найвищого. */
enum class Rank { OWNER, ADMIN, MEMBER, NONE, OUTCAST }

/** Учасник, який зараз у кімнаті. [avatar]: відбиток фото; порожній, якщо фото немає; null, якщо про нього не сказано. */
class Occupant(val nick: String, val jid: String, val rank: Rank, val canSpeak: Boolean, val avatar: String? = null)

class RoomInfo(val name: String, val description: String, val hasArchive: Boolean, val isMembersOnly: Boolean, val hasPassword: Boolean, val canModerate: Boolean = false,
  /** Адреси учасників видно всім. */
  val showsAddresses: Boolean = false,
  /** Писати можуть не всі. */
  val isModerated: Boolean = false,
  /** Скільки людей зараз у кімнаті. */
  val occupants: Int = 0)

/** Кімната або стрічка, яку сервер показує всім. */
class PublicRoom(val room: String, val name: String)

data class Bookmark(val room: String, val name: String, val nick: String, val password: String, val autojoin: Boolean)

enum class RoomExit {
  /** Повернутися можна й варто: сервер перезапускається або втратив нас. */
  LOST,
  /** Нік зайнятий. */
  CONFLICT,
  /** Потрібен пароль, запрошення або дозвіл. */
  DENIED,
  KICKED,
  DESTROYED,
}

/** Запит сторінки архіву. Порожній [before] означає найновішу сторінку, null означає рух уперед. */
class ArchiveQuery(val id: String, val with: String?, val after: String?, val before: String?, val startMillis: Long, val limit: Int, val room: String? = null)

/** Повідомлення завжди від старих до нових. [complete]: далі в напрямку запиту нічого немає. */
class ArchivePage(val messages: List<ChatMessage>, val first: String, val last: String, val complete: Boolean)

enum class ArchiveFailure {
  /** Сервер уже видалив повідомлення, від якого ми рахували. */
  EXPIRED,
  /** Сервер не має архіву або відмовив. */
  REFUSED,
  NO_ANSWER,
}

/** Події з'єднання. Приходять у потоці бібліотеки, приймач сам переходить у CoreThread. */
interface TransportListener {
  fun onOnline(resumed: Boolean)
  fun onOffline(failure: ConnectFailure?)
  /** Вхід відбувся. [guard]: чого вимагати надалі; [method]: яким способом увійшли. */
  fun onGuard(guard: Guard, method: String)
  /** Найбільший файл, який приймає сервер; 0: без обмеження. */
  fun onUploadLimit(bytes: Long)
  fun onRoster(items: List<RosterItem>)
  fun onPresence(jid: String, online: Boolean)
  /** Присутність людини з підписом OpenPGP (XEP-0027). [status]: підписаний текст. */
  fun onSigned(jid: String, signed: String, status: String)
  fun onSubscriptionRequest(jid: String)
  fun onMessage(message: ChatMessage)
  fun onArchivePage(queryId: String, page: ArchivePage)
  fun onArchiveFailed(queryId: String, failure: ArchiveFailure)
  /** Сервер підтвердив, що прийняв станзу. */
  fun onAccepted(stanzaId: String)
  fun onRejected(stanzaId: String, error: String)
  /** Ми в кімнаті. Перед цим надходять усі присутні. [created]: кімнати не було, вона чекає на налаштування. */
  fun onRoomJoined(room: String, nick: String, created: Boolean)
  fun onRoomLeft(room: String, exit: RoomExit, reason: String)
  fun onOccupant(room: String, occupant: Occupant)
  fun onOccupantLeft(room: String, nick: String)
  fun onRoomSubject(room: String, subject: String)
  fun onInvitation(room: String, from: String, reason: String, password: String, isDirect: Boolean = true)
  /** [isAll]: повний список після входу, а не одна зміна. Кімнати й стрічки [areFeeds] зберігаються окремо. */
  fun onBookmarks(bookmarks: List<Bookmark>, isAll: Boolean, areFeeds: Boolean = false)
  fun onBookmarkRemoved(room: String)
  /** Новий аватар; порожній [key]: його прибрано. */
  fun onAvatar(jid: String, key: String, isVCard: Boolean)
  /** Список пристроїв із шифруванням змінився. */
  fun onDevices(scheme: Scheme, jid: String, devices: List<Int>)
  /** Повний список заблокованих адрес (XEP-0191): після входу та після кожної зміни з будь-якого пристрою. */
  fun onBlocked(jids: Set<String>)
  /** Запит сеансу дзвінка. [reply] отримує null або вид помилки. */
  fun onJingle(request: JingleRequest, reply: (String?) -> Unit)
  /** Станза не потрапила до черги з'єднання, її треба надіслати знову. */
  fun onNotSent(stanzaId: String)
}

/** З'єднання з XMPP-сервером. Методи не блокують. */
interface Transport {
  fun connect()
  /** Людина погодилась увійти, навіть якщо колишнього захисту немає. */
  fun resetGuard()
  /** Змінює пароль на сервері. [done]: текст відмови або null; null разом із isUnknown: відповіді не було, і невідомо, який пароль тепер діє. */
  fun changePassword(password: String, done: (error: String?, isUnknown: Boolean) -> Unit)
  /** З яким паролем входити надалі. */
  fun usePassword(password: String)
  fun sendMessage(message: Outgoing)
  fun sendDelivered(to: String, stanzaId: String)
  fun sendDisplayed(to: String, stanzaId: String, isRoom: Boolean = false)
  /** Відповідь приходить у [TransportListener.onArchivePage] або onArchiveFailed. */
  fun queryArchive(query: ArchiveQuery)
  /** На цей запит більше не чекають: отримане для нього не потрібне. */
  fun forgetArchive(queryId: String)
  fun addContact(jid: String, name: String)
  fun removeContact(jid: String)
  fun approveSubscription(jid: String)
  /** Блокує адресу на сервері або знімає блокування. [done] отримує null або текст помилки. */
  fun setBlocked(jid: String, blocked: Boolean, done: (String?) -> Unit)
  fun setActive(active: Boolean)
  /** Підпис OpenPGP, який додається до присутності для контактів; null: прибрати. */
  fun setSigned(signed: String?)
  /** Показує той самий підпис учасникам кімнати. */
  fun introduce(room: String, nick: String)
  /** Просить сервер будити додаток через його шлюз сповіщень. [done] отримує адресу шлюзу та причину відмови. */
  fun enablePush(node: String, done: (service: String, error: String) -> Unit)
  fun disablePush(service: String, node: String)

  // Методи з [done] відповідають у довільному потоці; null замість тексту помилки означає успіх

  fun requestSlot(name: String, size: Long, mime: String, done: (Slot?, String) -> Unit)
  /** null: за адресою немає кімнати або сервер не відповів. */
  fun roomInfo(room: String, done: (RoomInfo?) -> Unit)
  /** Адреса служби кімнат власного сервера. */
  fun roomService(done: (String?) -> Unit)
  /** Створює стрічку новин (XEP-0472); [done] отримує її адресу або текст помилки. */
  /** Відкриті кімнати й стрічки сервера [server], а якщо він порожній, то власного. null: відповіді немає. */
  fun publicRooms(server: String, done: (List<PublicRoom>?) -> Unit)
  fun createFeed(title: String, description: String, done: (String?, String) -> Unit)
  /** [sinceMillis]: з якого часу прислати історію, якщо кімната не має архіву; 0: не присилати. */
  fun joinRoom(room: String, nick: String, password: String, sinceMillis: Long)
  fun leaveRoom(room: String, nick: String)
  /** Чи кімната ще вважає нас присутніми (XEP-0410). */
  fun checkRoom(room: String, nick: String, done: (Boolean) -> Unit)
  /** Змінює лише [values], решта налаштувань лишається. */
  fun configureRoom(room: String, values: Map<String, String>, done: (String?) -> Unit)
  fun setSubject(room: String, subject: String)
  fun roomMembers(room: String, done: (Map<String, Rank>) -> Unit)
  fun setRank(room: String, jid: String, rank: Rank, done: (String?) -> Unit)
  fun kick(room: String, nick: String, done: (String?) -> Unit)
  /** Прибирає чуже повідомлення в усіх (XEP-0425); [id]: номер, який дала кімната. */
  fun moderate(room: String, id: String, done: (String?) -> Unit)
  fun destroyRoom(room: String, done: (String?) -> Unit)
  fun invite(room: String, jid: String, password: String)
  fun saveBookmark(bookmark: Bookmark, done: (String?) -> Unit)
  fun removeBookmark(room: String, done: (String?) -> Unit)
  fun fetchAvatar(key: String, done: (ByteArray?) -> Unit)
  /** null прибирає аватар. [isOpen]: чи видно його не лише контактам; null: як було. */
  fun publishAvatar(image: ByteArray?, width: Int, height: Int, isOpen: Boolean?, done: (String?) -> Unit)
  /** Змінює видимість уже опублікованого аватара. */
  fun setAvatarOpen(isOpen: Boolean, done: (String?) -> Unit)
  /** Пристрої з шифруванням; null: відповіді не було. */
  fun fetchDevices(scheme: Scheme, jid: String, done: (DeviceList?) -> Unit)
  fun fetchBundle(scheme: Scheme, jid: String, device: Int, done: (Bundle?) -> Unit)
  fun publishDevices(scheme: Scheme, devices: List<Int>, done: (String?) -> Unit)
  fun publishBundle(scheme: Scheme, device: Int, bundle: Bundle, done: (String?) -> Unit)
  /** Прибирає ключі власного пристрою. */
  fun removeBundle(scheme: Scheme, device: Int)
  fun publishRoomAvatar(room: String, image: ByteArray?, done: (String?) -> Unit)
  /** Домовленість про дзвінок (XEP-0353). */
  fun sendCall(to: String, action: String, sid: String, media: List<String>, device: Int?, reason: String)
  /** Запит сеансу дзвінка (XEP-0166) із готовим вмістом [inner]. */
  fun sendJingle(to: String, action: String, sid: String, inner: String, done: (String?) -> Unit)
  /** Служби STUN і TURN власного сервера; порожньо, якщо він їх не має. */
  fun iceServers(done: (List<IceServer>) -> Unit)
  /** Перевіряє, чи з'єднання живе; якщо ні, розриває його. */
  fun ping()
  /** Мережа змінилась: старе з'єднання вважається мертвим. */
  fun drop()
  fun close()

  fun interface Factory {
    fun create(credentials: Credentials, listener: TransportListener): Transport
  }
}

/** [isRefused]: сервер людини не дозволив дізнатися, чи є в неї пристрої з шифруванням. */
class DeviceList(val ids: List<Int>, val isRefused: Boolean = false)
