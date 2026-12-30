package jabberx.core

import android.util.Log
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Єдиний потік ядра. Назву "TDLib thread" збережено, бо її видно в журналах застосунку. */
object CoreThread {
  private val executor = ScheduledThreadPoolExecutor(1) { task ->
    Thread(task, "TDLib thread").apply { isDaemon = true }
  }

  @JvmStatic
  fun post(task: Runnable) = executor.execute(guard(task))

  @JvmStatic
  fun postDelayed(task: Runnable, delaySeconds: Double) {
    executor.schedule(guard(task), (delaySeconds * 1000.0).toLong(), TimeUnit.MILLISECONDS)
  }

  // Без цього виняток із запланованого завдання зник би безслідно
  private fun guard(task: Runnable) = Runnable {
    try {
      task.run()
    } catch (t: Throwable) {
      Log.e(TAG, "Необроблений виняток у потоці ядра", t)
    }
  }
}

internal const val TAG = "jabberx"
