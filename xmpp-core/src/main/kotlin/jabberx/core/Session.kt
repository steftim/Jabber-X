package jabberx.core

import android.util.Log
import org.drinkless.tdlib.TdApi
import java.io.File

/** Приймач відповіді або оновлення. */
fun interface Receiver {
  fun receive(result: TdApi.Object)
}

/**
 * Стан одного облікового запису. Усі методи викликаються лише в [CoreThread].
 *
 * Етап 1: життєвий цикл без мережі. XMPP-з'єднання додається на етапі 2.
 */
class Session(private val updates: Receiver) {
  private var state: TdApi.AuthorizationState = TdApi.AuthorizationStateWaitTdlibParameters()
  private var connection: TdApi.ConnectionState = TdApi.ConnectionStateReady()
  private val options = LinkedHashMap<String, TdApi.OptionValue>()
  private val reportedAsMissing = HashSet<String>()

  private val isClosed: Boolean
    get() = state is TdApi.AuthorizationStateClosed

  fun start() {
    setOption("version", TdApi.OptionValueString(VERSION))
    setOption("commit_hash", TdApi.OptionValueString(COMMIT))
    updates.receive(TdApi.UpdateAuthorizationState(state))
  }

  fun handle(query: TdApi.Function<*>, reply: Receiver) {
    if (isClosed) {
      reply.receive(TdApi.Error(500, "Request aborted"))
      return
    }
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
        close()
      }
      is TdApi.LogOut -> {
        reply.receive(TdApi.Ok())
        setState(TdApi.AuthorizationStateLoggingOut())
        close()
      }

      is TdApi.GetOption -> reply.receive(options[query.name] ?: TdApi.OptionValueEmpty())
      is TdApi.SetOption -> {
        setOption(query.name, query.value ?: TdApi.OptionValueEmpty())
        reply.receive(TdApi.Ok())
      }

      is TdApi.SetNetworkType -> {
        reply.receive(TdApi.Ok())
        setConnection(
          if (query.type is TdApi.NetworkTypeNone) TdApi.ConnectionStateWaitingForNetwork()
          else TdApi.ConnectionStateReady()
        )
      }

      is TdApi.GetApplicationConfig -> reply.receive(TdApi.JsonValueObject(emptyArray()))
      is TdApi.GetProxies -> reply.receive(TdApi.AddedProxies(emptyArray()))
      is TdApi.DisableProxy -> reply.receive(TdApi.Ok())

      else -> reply.receive(SyncFunctions.executeOrNull(query) ?: notImplemented(query))
    }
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
    reply.receive(TdApi.Ok())
    setConnection(connection, force = true)
    setState(TdApi.AuthorizationStateWaitPhoneNumber())
  }

  private fun close() {
    setState(TdApi.AuthorizationStateClosing())
    setState(TdApi.AuthorizationStateClosed())
  }

  private fun setState(newState: TdApi.AuthorizationState) {
    state = newState
    updates.receive(TdApi.UpdateAuthorizationState(newState))
  }

  private fun setConnection(newState: TdApi.ConnectionState, force: Boolean = false) {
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
    const val VERSION = "0.1.0"
    const val COMMIT = "jabberx"
  }
}
