package jabberx.core

import android.util.Log
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.UUID

/** Приймач відповіді або оновлення. */
fun interface Receiver {
  fun receive(result: TdApi.Object)
}

/**
 * Стан одного облікового запису. Усі методи викликаються лише в [CoreThread].
 *
 * Відповідає за вхід, вихід і параметри; усе, що потребує входу, робить [Account].
 */
class Session(receiver: Receiver) {
  private val updates = Receiver { receiver.receive(CoreTexts.show(it)) }
  private var state: TdApi.AuthorizationState = TdApi.AuthorizationStateWaitTdlibParameters()
  private var connection: TdApi.ConnectionState = TdApi.ConnectionStateReady()
  private var hasNetwork = true
  private val options = LinkedHashMap<String, TdApi.OptionValue>()
  private var store: Store? = null
  private var mediaDirectory: File? = null
  private var account: Account? = null
  private var login: Transport? = null
  /** Адреса й пароль, які сервер щойно відхилив. */
  private var refused: Pair<String, String>? = null
  private val reportedAsMissing = HashSet<String>()

  private val isClosed: Boolean
    get() = state is TdApi.AuthorizationStateClosed

  fun start() {
    setOption("version", TdApi.OptionValueString(VERSION))
    setOption("commit_hash", TdApi.OptionValueString(COMMIT))
    // Кімнати XMPP не мають межі, після якої групу треба перетворювати на «супергрупу»
    setOption("basic_group_size_max", TdApi.OptionValueInteger(100_000))
    updates.receive(TdApi.UpdateAuthorizationState(state))
  }

  fun handle(query: TdApi.Function<*>, receiver: Receiver) {
    val reply = Receiver { receiver.receive(CoreTexts.show(it)) }
    if (isClosed) {
      reply.receive(TdApi.Error(500, "Request aborted"))
      return
    }
    // Мову можна вибрати ще до входу
    Languages.handle(query)?.let { reply.receive(it); return }
    when (query) {
      is TdApi.SetAlarm ->
        if (query.seconds <= 0.0) {
          reply.receive(TdApi.Ok())
        } else {
          CoreThread.postDelayed({ reply.receive(TdApi.Ok()) }, query.seconds)
        }

      is TdApi.SetTdlibParameters -> initialize(query, reply)
      is TdApi.GetAuthorizationState -> reply.receive(state)
      is TdApi.GetCurrentState -> reply.receive(currentState())
      is TdApi.Close, is TdApi.Destroy -> {
        reply.receive(TdApi.Ok())
        close(erase = query is TdApi.Destroy)
      }
      is TdApi.LogOut -> {
        reply.receive(TdApi.Ok())
        setState(TdApi.AuthorizationStateLoggingOut())
        close(erase = true)
      }
      is SignIn -> signIn(query, reply)

      is TdApi.GetOption -> reply.receive(options[query.name] ?: TdApi.OptionValueEmpty())
      is TdApi.SetOption -> {
        setOption(query.name, query.value ?: TdApi.OptionValueEmpty())
        if (query.name == "language_pack_database_path") (query.value as? TdApi.OptionValueString)?.value?.let(Languages::open)
        if (query.name == LANGUAGE) CoreTexts.use((query.value as? TdApi.OptionValueString)?.value.orEmpty())
        account?.onOption(query.name, query.value)
        reply.receive(TdApi.Ok())
      }

      is TdApi.SetNetworkType -> {
        reply.receive(TdApi.Ok())
        hasNetwork = query.type !is TdApi.NetworkTypeNone
        account?.setNetwork(hasNetwork) ?: setConnection(idleConnection())
      }

      is TdApi.GetApplicationConfig -> reply.receive(TdApi.JsonValueObject(emptyArray()))
      is TdApi.GetProxies -> reply.receive(TdApi.AddedProxies(emptyArray()))
      is TdApi.DisableProxy -> reply.receive(TdApi.Ok())

      else -> if (!answerLater(query, reply)) reply.receive(accountAnswer(query) ?: SyncFunctions.executeOrNull(query) ?: notImplemented(query))
    }
  }

  private fun answerLater(query: TdApi.Function<*>, reply: Receiver): Boolean = try {
    account?.handleLater(query, reply::receive) ?: false
  } catch (e: RuntimeException) {
    Log.e(TAG, "Помилка обробки ${query.javaClass.simpleName}", e)
    reply.receive(TdApi.Error(500, "Internal error: ${e.javaClass.simpleName}"))
    true
  }

  // Без відповіді інтерфейс чекав би вічно
  private fun accountAnswer(query: TdApi.Function<*>): TdApi.Object? = try {
    account?.handle(query)
  } catch (e: RuntimeException) {
    Log.e(TAG, "Помилка обробки ${query.javaClass.simpleName}", e)
    TdApi.Error(500, "Internal error: ${e.javaClass.simpleName}")
  }

  private fun initialize(query: TdApi.SetTdlibParameters, reply: Receiver) {
    if (state !is TdApi.AuthorizationStateWaitTdlibParameters) {
      reply.receive(TdApi.Error(400, "Unexpected setTdlibParameters"))
      return
    }
    val directory = File(query.databaseDirectory)
    if (!directory.isDirectory && !directory.mkdirs()) {
      reply.receive(TdApi.Error(400, "Can't create directory $directory"))
      return
    }
    val database = Store(File(directory, "jabberx.db"))
    store = database
    mediaDirectory = File(query.filesDirectory.orEmpty().ifEmpty { query.databaseDirectory }, "media")
    reply.receive(TdApi.Ok())
    setConnection(connection, force = true)
    // Застосунок один раз запропонує мову системи, якщо для неї є переклад
    Languages.suggested()?.let { setOption("suggested_language_pack_id", TdApi.OptionValueString(it)) }
    val saved = database.account()
    if (saved != null) {
      open(database, saved, null, EventRelay())
    } else {
      setState(TdApi.AuthorizationStateWaitPhoneNumber())
    }
  }

  /** [transport]: з'єднання, через яке щойно виконано вхід, або null після перезапуску. */
  private fun open(database: Store, row: AccountRow, transport: Transport?, relay: EventRelay) {
    val opened = Account(database, row, mediaDirectory!!, updates::receive, ::setConnection)
    account = opened
    options.forEach { (name, value) -> opened.onOption(name, value) }
    options["my_id"] = TdApi.OptionValueInteger(opened.myId)
    opened.announceSelf()
    setState(TdApi.AuthorizationStateReady())
    opened.announceData()
    if (!hasNetwork) opened.setNetwork(false)
    opened.start(transport, relay)
  }

  private fun signIn(query: SignIn, reply: Receiver) {
    val database = store
    val jid = Address.normalize(query.jid)
    when {
      database == null || state !is TdApi.AuthorizationStateWaitPhoneNumber -> return reply.receive(TdApi.Error(400, "Unexpected signIn"))
      login != null -> return reply.receive(TdApi.Error(429, "Already signing in"))
      jid == null -> return reply.receive(TdApi.Error(400, "Invalid address"))
    }
    val port = if (query.port in 1..65535) query.port else 5222
    val resource = "jabberX-" + UUID.randomUUID().toString().take(8)
    val credentials = Credentials(jid, query.password, query.host.trim(), port, query.trustedCertificate, resource, Guard(rule = if (query.allowsUnbound) Guard.Rule.TRY else Guard.Rule.NEW))
    val attempt = query.jid to query.password
    val relay = EventRelay()
    val transport = Core.transportFactory.create(credentials, relay)
    login = transport
    relay.onConnectResult = handler@{ failure, online ->
      relay.onConnectResult = null
      login = null
      when {
        isClosed -> transport.close()
        online -> {
          val row = try {
            AccountRow(jid, Core.vault.encrypt(query.password), credentials.host, port, credentials.certificate, resource).also(database::saveAccount)
          } catch (e: Exception) {
            // Сховище ключів або диск відмовили: без відповіді вікно входу чекало б вічно
            Log.e(TAG, "Обліковий запис не збережено", e)
            transport.close()
            reply.receive(TdApi.Error(500, "Can’t save the account on this device: ${e.message ?: e.javaClass.simpleName}"))
            return@handler true
          }
          reply.receive(TdApi.Ok())
          open(database, row, transport, relay)
        }
        else -> {
          transport.close()
          reply.receive(when (failure) {
            is ConnectFailure.BadCredentials -> TdApi.Error(401, "Wrong address or password")
            is ConnectFailure.UntrustedCertificate -> TdApi.Error(SignIn.ERROR_CERTIFICATE, failure.sha256)
            // Хибний пароль імовірніший, тож про посередника йдеться, лише коли людина в паролі впевнена
            is ConnectFailure.BindingRefused -> if (attempt == refused) TdApi.Error(SignIn.ERROR_BINDING, "") else TdApi.Error(401, "Wrong address or password").also { refused = attempt }
            is ConnectFailure.Unprotected -> TdApi.Error(503, "The server doesn’t offer a protected sign-in")
            is ConnectFailure.Other -> TdApi.Error(503, failure.message)
            null -> TdApi.Error(503, "Connection closed")
          })
        }
      }
      true
    }
    transport.connect()
  }

  private fun close(erase: Boolean) {
    login?.close()
    login = null
    account?.close()
    account = null
    store?.let { if (erase) it.delete() else it.close() }
    if (erase) mediaDirectory?.deleteRecursively()
    store = null
    setState(TdApi.AuthorizationStateClosing())
    setState(TdApi.AuthorizationStateClosed())
  }

  private fun setState(newState: TdApi.AuthorizationState) {
    state = newState
    updates.receive(TdApi.UpdateAuthorizationState(newState))
  }

  private fun idleConnection() =
    if (hasNetwork) TdApi.ConnectionStateReady() else TdApi.ConnectionStateWaitingForNetwork()

  private fun setConnection(newState: TdApi.ConnectionState) = setConnection(newState, false)

  private fun setConnection(newState: TdApi.ConnectionState, force: Boolean) {
    if (force || connection.constructor != newState.constructor) {
      connection = newState
      // До ініціалізації застосунок не очікує стану з'єднання
      if (state !is TdApi.AuthorizationStateWaitTdlibParameters || force) {
        updates.receive(TdApi.UpdateConnectionState(newState))
      }
    }
  }

  private fun setOption(name: String, value: TdApi.OptionValue) {
    if (value is TdApi.OptionValueEmpty) options.remove(name) else options[name] = value
    updates.receive(TdApi.UpdateOption(name, value))
  }

  private fun currentState(): TdApi.Updates {
    val result = options.mapTo(ArrayList<TdApi.Update>()) { TdApi.UpdateOption(it.key, it.value) }
    result.add(TdApi.UpdateAuthorizationState(state))
    result.add(TdApi.UpdateConnectionState(connection))
    return TdApi.Updates(result.toTypedArray())
  }

  private fun notImplemented(query: TdApi.Function<*>): TdApi.Error {
    val name = query.javaClass.simpleName
    if (reportedAsMissing.add(name)) {
      Log.w(TAG, "Запит ще не реалізовано: $name")
    }
    return TdApi.Error(501, "Not implemented: $name")
  }

  companion object {
    const val LANGUAGE = "language_pack_id"
    const val VERSION = "0.1.0"
    const val COMMIT = "jabberx"
  }
}
