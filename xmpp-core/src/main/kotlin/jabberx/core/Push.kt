package jabberx.core

/**
 * Пробудження через шлюз XEP-0357, щоб не тримати постійного з'єднання.
 * [Core.pushNode] містить усе, що потрібно шлюзу, тому сам шлюз нічого не зберігає.
 */
class Push(private val store: Store, private val transport: () -> Transport?, private val changed: () -> Unit) {
  /** Порожньо, доки сервер не відмовив. */
  var problem = ""
    private set
  private var asked = 0

  /** Сервер уже знає теперішню адресу, тож з'єднання можна не берегти. */
  val isReady get() = Core.pushNode.isNotEmpty() && problem.isEmpty() && store.option(NODE) == Core.pushNode

  /** Приводить підписку на сервері до потрібного стану. [isNew]: сесія нова, і підписка могла загубитися. */
  fun sync(isNew: Boolean) {
    val transport = transport() ?: return
    val node = Core.pushNode
    val known = store.option(NODE).orEmpty()
    val number = ++asked
    if (known.isNotEmpty() && known != node) {
      transport.disablePush(store.option(SERVICE).orEmpty(), known)
      store.setOption(NODE, "")
    }
    problem = ""
    if (node.isEmpty() || (!isNew && known == node)) return changed()
    transport.enablePush(node) { service, error ->
      CoreThread.post {
        if (number != asked) return@post
        problem = error
        store.setOption(SERVICE, service)
        store.setOption(NODE, if (error.isEmpty()) node else "")
        changed()
      }
    }
  }

  private companion object {
    const val NODE = "push_node"
    const val SERVICE = "push_service"
  }
}
