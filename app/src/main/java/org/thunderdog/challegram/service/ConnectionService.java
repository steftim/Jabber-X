package org.thunderdog.challegram.service;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.thunderdog.challegram.Log;
import org.thunderdog.challegram.MainActivity;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.telegram.TdlibAccount;
import org.thunderdog.challegram.telegram.TdlibManager;
import org.thunderdog.challegram.unsorted.AppContext;

import jabberx.core.Core;

/** Тримає процес живим, поки є обліковий запис: сповіщення приходять через власне з'єднання, без служб Google. */
public class ConnectionService extends Service {
  private static final String CHANNEL_ID = "xmpp_connection";
  private static final int NOTIFICATION_ID = 0x786d70;
  /** Частіше під час сну Android будильники не пускає. */
  private static final long CHECK_INTERVAL_MS = 9 * 60 * 1000;

  public static void update (Context context, boolean isNeeded) {
    Intent intent = new Intent(context, ConnectionService.class);
    if (!isNeeded) {
      context.stopService(intent);
      return;
    }
    try {
      ContextCompat.startForegroundService(context, intent);
    } catch (RuntimeException e) {
      // Android забороняє запуск із фону; сервіс запуститься, щойно відкриють застосунок
      Log.w("Cannot start connection service", e);
    }
  }

  @Override
  public int onStartCommand (Intent intent, int flags, int startId) {
    startForeground(NOTIFICATION_ID, createNotification());
    AppContext.init(getApplicationContext());
    if (!wakeUpAccounts()) {
      stopForeground(STOP_FOREGROUND_REMOVE);
      stopSelf();
      return START_NOT_STICKY;
    }
    scheduleCheck(this);
    return START_STICKY;
  }

  private static boolean wakeUpAccounts () {
    boolean hasAccounts = false;
    for (TdlibAccount account : TdlibManager.instance()) {
      if (!account.isUnauthorized()) {
        account.tdlib().wakeUp();
        hasAccounts = true;
      }
    }
    return hasAccounts;
  }

  private Notification createNotification () {
    NotificationManager manager = getSystemService(NotificationManager.class);
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      NotificationChannel channel = new NotificationChannel(CHANNEL_ID, Lang.getString(R.string.XmppConnectionChannel), NotificationManager.IMPORTANCE_MIN);
      channel.setShowBadge(false);
      manager.createNotificationChannel(channel);
    }
    PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
    return new NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.drawable.baseline_sync_white_24)
      .setContentTitle(Lang.getString(R.string.XmppConnectionActive))
      .setContentIntent(open)
      .setOngoing(true)
      .setShowWhen(false)
      .setPriority(NotificationCompat.PRIORITY_MIN)
      .build();
  }

  private static PendingIntent checkIntent (Context context) {
    return PendingIntent.getBroadcast(context, 0, new Intent(context, CheckReceiver.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  private static void scheduleCheck (Context context) {
    AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
    alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + CHECK_INTERVAL_MS, checkIntent(context));
  }

  @Override
  public void onDestroy () {
    ((AlarmManager) getSystemService(ALARM_SERVICE)).cancel(checkIntent(this));
    super.onDestroy();
  }

  @Nullable
  @Override
  public IBinder onBind (Intent intent) {
    return null;
  }

  /** Перевірка з'єднання за будильником. */
  public static class CheckReceiver extends BroadcastReceiver {
    @Override
    public void onReceive (Context context, Intent intent) {
      Core.checkConnections();
      scheduleCheck(context);
    }
  }

  /** Запуск після ввімкнення телефону й після оновлення застосунку. */
  public static class StartReceiver extends BroadcastReceiver {
    @Override
    public void onReceive (Context context, Intent intent) {
      String action = intent.getAction();
      if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
        update(context, true);
      }
    }
  }
}
