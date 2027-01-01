package jabberx.app

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ComponentInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.thunderdog.challegram.MainActivity
import org.thunderdog.challegram.service.ConnectionService
import org.thunderdog.challegram.service.UnifiedPush
import org.thunderdog.challegram.telegram.Tdlib
import org.thunderdog.challegram.telegram.TdlibManager

/**
 * Запуск справжнього застосунку й служб у емуляторі: docker/emulator/app-test.sh.
 * Облікових записів не чіпає, тож проходить і з ними, і без них.
 */
@Suppress("DEPRECATION")
class StartupTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context: Context = instrumentation.targetContext

  private fun eventually(what: String, check: () -> Boolean) {
    val end = SystemClock.uptimeMillis() + 15_000
    while (!check()) { assertTrue("Не дочекалися: $what", SystemClock.uptimeMillis() < end); SystemClock.sleep(50) }
  }

  private fun declared() = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
    PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS or PackageManager.GET_PERMISSIONS or PackageManager.GET_DISABLED_COMPONENTS)

  private fun components(): List<String> = declared().run { listOf<Array<out ComponentInfo>?>(activities, services, receivers, providers).flatMap { all -> all.orEmpty().map { it.name } } }

  private fun isConnectionServiceRunning() = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
    .getRunningServices(Int.MAX_VALUE).any { it.service.className == ConnectionService::class.java.name }

  private fun hasAccounts() = TdlibManager.instance().any { !it.isUnauthorized }

  private fun checkConnectionService() {
    if (hasAccounts()) return eventually("служба з'єднання") { isConnectionServiceRunning() }
    // Без облікових записів службі нічого тримати; система зупинила б застосунок, якби вона не показала сповіщення
    SystemClock.sleep(1000)
    eventually("служба зупинилася") { !isConnectionServiceRunning() }
  }

  @Test fun everyDeclaredComponentExists() {
    val missing = components().filter { runCatching { Class.forName(it, false, context.classLoader) }.isFailure }
    assertEquals(emptyList<String>(), missing)
  }

  @Test fun nothingNeedsGoogleServices() {
    val names = components() + declared().requestedPermissions.orEmpty()
    assertEquals(emptyList<String>(), names.filter { it.startsWith("com.google.") })
  }

  @Test fun mainScreenOpens() {
    val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    fun views(v: View): Int = 1 + if (v is ViewGroup) (0 until v.childCount).sumOf { views(v.getChildAt(it)) } else 0
    try {
      eventually("головний екран") {
        var ready = false
        instrumentation.runOnMainSync { ready = activity.window.decorView.let { it.isLaidOut && it.width > 0 && views(it) > 15 } }
        ready
      }
      eventually("стан облікового запису") { TdlibManager.instance().current().let { it != null && it.authorizationStatus() != Tdlib.Status.UNKNOWN } }
    } finally { instrumentation.runOnMainSync(activity::finish) }
  }

  @Test fun connectionStartsAfterBootAndUpdate() {
    for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
      val receivers = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0).map { it.activityInfo.name }
      assertTrue(action, ConnectionService.StartReceiver::class.java.name in receivers)
      instrumentation.runOnMainSync { ConnectionService.StartReceiver().onReceive(context, Intent(action)) }
      checkConnectionService()
    }
  }

  @Test fun alarmKeepsConnection() {
    instrumentation.runOnMainSync { ConnectionService.CheckReceiver().onReceive(context, Intent()) }
    checkConnectionService()
  }

  /** Приймач відкритий для всіх, тож чужий застосунок може надіслати йому будь-що, зокрема порожній токен, коли реєстрації немає */
  @Test fun strangePushIsIgnored() {
    val before = context.getSharedPreferences("unifiedpush", Context.MODE_PRIVATE).all
    for (action in listOf("NEW_ENDPOINT", "MESSAGE", "UNREGISTERED", "REGISTRATION_FAILED", "TEMP_UNAVAILABLE", "???")) for (token in listOf(null, "", "strange")) {
      val intent = Intent("org.unifiedpush.android.connector.$action").putExtra("token", token).putExtra("endpoint", "https://example.org/push")
      instrumentation.runOnMainSync { UnifiedPush.Receiver().onReceive(context, intent) }
    }
    assertEquals(before, context.getSharedPreferences("unifiedpush", Context.MODE_PRIVATE).all)
  }
}
