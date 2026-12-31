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
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.core.app.AlarmManagerCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

import org.thunderdog.challegram.Log;
import org.thunderdog.challegram.MainActivity;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.telegram.TdlibAccount;
import org.thunderdog.challegram.telegram.TdlibManager;
import org.thunderdog.challegram.unsorted.AppContext;

import jabberx.core.Core;

/**
 * Тримає процес живим, поки є обліковий запис: сповіщення приходять через власне з'єднання, без служб Google.
 * Якщо про нові повідомлення сповіщає UnifiedPush, працює лише стільки, скільки треба, щоб їх забрати.
 */
public class ConnectionService extends Service {
  private static final String CHANNEL_ID = "xmpp_connection";
  private static final int NOTIFICATION_ID = 0x786d70;
  /** Частіше під час сну Android будильники не пускає. */
  private static final long CHECK_INTERVAL_MS = 9 * 60 * 1000;
  /** Запобіжник на випадок, якщо сповіщення загубилося дорогою. */
  private static final long SLEEP_CHECK_INTERVAL_MS = 60 * 60 * 1000;
  private static final long WORK_MS = 45 * 1000;

  private static volatile boolean canSleep;
  private static volatile ConnectionService running;
  private final Handler handler = new Handler(Looper.getMainLooper());

  /** [canSleep]: про нові повідомлення сповістить UnifiedPush. */
  public static void update (Context context, boolean isNeeded, boolean canSleep) {
    ConnectionService.canSleep = isNeeded && canSleep;
    if (!isNeeded) {
      context.stopService(new Intent(context, ConnectionService.class));
      return;
    }
    if (canSleep) {
      ConnectionService service = running;
      if (service != null) {
        service.handler.post(service::stopLater);
      } else {
        scheduleCheck(context);
      }
      return;
    }
    start(context);
  }

  /** Забирає нові повідомлення, навіть якщо процес щойно створено. */
  public static void wake (Context context) {
    Core.checkConnections();
    start(context);
  }

  private void stopLater () {
    handler.removeCallbacksAndMessages(null);
    handler.postDelayed(() -> {
      if (canSleep) {
        stopSelf();
      }
    }, WORK_MS);
  }

  private static void start (Context context) {
    try {
      ContextCompat.startForegroundService(context, new Intent(context, ConnectionService.class));
    } catch (RuntimeException e) {
      // Android забороняє запуск із фону; сервіс запуститься, щойно відкриють застосунок
      Log.w("Cannot start connection service", e);
      AppContext.init(context.getApplicationContext());
      wakeUpAccounts();
    }
  }

  @Override
  public int onStartCommand (Intent intent, int flags, int startId) {
    startForeground(NOTIFICATION_ID, createNotification());
    AppContext.init(getApplicationContext());
    if (!wakeUpAccounts()) {
      ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
      stopSelf();
      return START_NOT_STICKY;
    }
    running = this;
    scheduleCheck(this);
    if (canSleep) {
      stopLater();
      return START_NOT_STICKY;
    }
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
    NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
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
    AlarmManagerCompat.setAndAllowWhileIdle(alarms, AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + (canSleep ? SLEEP_CHECK_INTERVAL_MS : CHECK_INTERVAL_MS), checkIntent(context));
  }

  @Override
  public void onDestroy () {
    running = null;
    handler.removeCallbacksAndMessages(null);
    if (!canSleep) {
      ((AlarmManager) getSystemService(ALARM_SERVICE)).cancel(checkIntent(this));
    }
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
      UnifiedPush.start(context);
      if (canSleep || running == null) {
        wake(context);
      } else {
        Core.checkConnections();
      }
      scheduleCheck(context);
    }
  }

  /** Запуск після ввімкнення телефону й після оновлення застосунку. */
  public static class StartReceiver extends BroadcastReceiver {
    @Override
    public void onReceive (Context context, Intent intent) {
      String action = intent.getAction();
      if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
        start(context);
      }
    }
  }
}
