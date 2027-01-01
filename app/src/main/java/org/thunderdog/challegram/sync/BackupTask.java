/*
 * This file is a part of JabberX
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package org.thunderdog.challegram.sync;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;

import androidx.annotation.NonNull;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.drinkless.tdlib.TdApi;
import org.thunderdog.challegram.Log;
import org.thunderdog.challegram.telegram.Tdlib;
import org.thunderdog.challegram.telegram.TdlibManager;
import org.thunderdog.challegram.unsorted.AppContext;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jabberx.core.BackupSchedule;
import jabberx.core.GetBackupSchedule;
import jabberx.core.SaveScheduledBackup;
import jabberx.core.SetBackupResult;

/** Копії за розкладом: пише їх у вибрану людиною теку й лишає кілька останніх. */
public class BackupTask extends Worker {
  private static final int KEPT = 3;
  private static final long TIMEOUT_MINUTES = 9; // Довше система роботі не дає

  public BackupTask (@NonNull Context context, @NonNull WorkerParameters params) {
    super(context, params);
  }

  private static String nameOf (int accountId) {
    return "backup:" + accountId;
  }

  /** Перша копія робиться одразу. */
  public static void schedule (int accountId, int days) {
    WorkManager manager = WorkManager.getInstance(AppContext.get());
    if (days <= 0) {
      manager.cancelUniqueWork(nameOf(accountId));
      return;
    }
    manager.enqueueUniquePeriodicWork(nameOf(accountId), ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
      new PeriodicWorkRequest.Builder(BackupTask.class, days, TimeUnit.DAYS)
        .setConstraints(new Constraints.Builder().setRequiresBatteryNotLow(true).build())
        .setInputData(new Data.Builder().putInt("account_id", accountId).build())
        .build());
  }

  private static <T extends TdApi.Object> T ask (Tdlib tdlib, TdApi.Function<T> function) throws IOException {
    final CountDownLatch latch = new CountDownLatch(1);
    final AtomicReference<T> answer = new AtomicReference<>();
    final AtomicReference<TdApi.Error> problem = new AtomicReference<>();
    tdlib.send(function, (result, error) -> {
      answer.set(result);
      problem.set(error);
      latch.countDown();
    });
    try {
      if (!latch.await(TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
        throw new IOException("Timeout");
      }
    } catch (InterruptedException e) {
      throw new IOException("Interrupted");
    }
    if (problem.get() != null) {
      throw new IOException(problem.get().message);
    }
    return answer.get();
  }

  @NonNull
  @Override
  public Result doWork () {
    final Context context = getApplicationContext();
    AppContext.init(context);
    final int accountId = getInputData().getInt("account_id", -1);
    final TdlibManager manager = TdlibManager.instance();
    if (!manager.hasAccount(accountId)) {
      schedule(accountId, 0);
      return Result.success();
    }
    final Tdlib tdlib = manager.tdlib(accountId);
    final BackupSchedule schedule;
    try {
      schedule = ask(tdlib, new GetBackupSchedule());
    } catch (IOException e) {
      // З облікового запису вийшли, або ядро ще не готове
      Log.i("Cannot read the schedule of copies", e);
      return Result.success();
    }
    if (schedule.days <= 0) {
      schedule(accountId, 0);
      return Result.success();
    }
    final File file = new File(context.getCacheDir(), "scheduled-" + accountId + ".ceb");
    String error = "";
    List<String> copies = new ArrayList<>();
    Collections.addAll(copies, schedule.copies);
    try {
      ask(tdlib, new SaveScheduledBackup(file.getPath()));
      copies.add(save(context.getContentResolver(), Uri.parse(schedule.folder), file, tdlib.account().getAddress()));
      while (copies.size() > KEPT) {
        delete(context.getContentResolver(), Uri.parse(copies.remove(0)));
      }
    } catch (IOException | RuntimeException e) {
      Log.e("Cannot save a scheduled copy", e);
      error = e.getMessage() != null ? e.getMessage() : e.toString();
    } finally {
      if (file.exists() && !file.delete()) {
        Log.w("Cannot delete the temporary copy");
      }
    }
    try {
      ask(tdlib, new SetBackupResult(error, copies.toArray(new String[0])));
    } catch (IOException e) {
      Log.e("Cannot remember the scheduled copy", e);
    }
    return Result.success();
  }

  private static String save (ContentResolver resolver, Uri folder, File file, String address) throws IOException {
    final String name = "jabberx-" + address + "-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date()) + ".ceb";
    final Uri parent = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder));
    final Uri document = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name);
    if (document == null) {
      throw new FileNotFoundException("The folder is not available");
    }
    boolean isSaved = false;
    try (InputStream in = new FileInputStream(file); OutputStream out = resolver.openOutputStream(document)) {
      if (out == null) {
        throw new FileNotFoundException("The folder is not available");
      }
      final byte[] buffer = new byte[65536];
      int n;
      while ((n = in.read(buffer)) != -1) {
        out.write(buffer, 0, n);
      }
      isSaved = true;
    } finally {
      if (!isSaved) {
        delete(resolver, document);
      }
    }
    return document.toString();
  }

  /** Копію могли прибрати й без нас. */
  private static void delete (ContentResolver resolver, Uri document) {
    try {
      DocumentsContract.deleteDocument(resolver, document);
    } catch (FileNotFoundException | RuntimeException e) {
      Log.i("Cannot delete an old copy", e);
    }
  }
}
