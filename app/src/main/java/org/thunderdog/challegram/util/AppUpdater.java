/*
 * This file is a part of JabberX
 * Copyright © 2014 (tgx-android@pm.me)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package org.thunderdog.challegram.util;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.widget.Toast;

import androidx.annotation.IntDef;
import androidx.annotation.Nullable;

import org.thunderdog.challegram.BaseActivity;
import org.thunderdog.challegram.BuildConfig;
import org.thunderdog.challegram.Log;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.U;
import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.navigation.ViewController;
import org.thunderdog.challegram.tool.Strings;
import org.thunderdog.challegram.tool.UI;
import org.thunderdog.challegram.unsorted.AppContext;
import org.thunderdog.challegram.unsorted.Settings;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.Arrays;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import jabberx.core.Release;
import jabberx.core.Releases;
import me.vkryl.android.AppInstallationUtil;
import me.vkryl.core.reference.ReferenceList;

/**
 * Updates from the releases on GitHub. Nothing is asked from GitHub in builds not made from a tag:
 * they are signed with another key and can't be updated to a release.
 */
public class AppUpdater {
  public interface Listener {
    void onAppUpdateStateChanged (@State int state, @State int oldState, boolean isApk);
    default void onAppUpdateDownloadProgress (long bytesDownloaded, long totalBytesToDownload) { }
  }

  @Retention(RetentionPolicy.SOURCE)
  @IntDef({
    State.NONE,
    State.CHECKING,
    State.AVAILABLE,
    State.DOWNLOADING,
    State.READY_TO_INSTALL
  })
  public @interface State {
    int NONE = 0; // No info whether there's an update
    int CHECKING = 1; // Checking whether there's any update
    int AVAILABLE = 2; // Available, but doing nothing
    int DOWNLOADING = 3; // Downloading an update
    int READY_TO_INSTALL = 4; // Update is downloaded and is ready to be installed
  }

  private static final long CHECK_INTERVAL_MS = TimeUnit.DAYS.toMillis(1);
  private static final long RETRY_INTERVAL_MS = TimeUnit.MINUTES.toMillis(15);
  private static final long PROGRESS_INTERVAL_MS = 200;

  // One thread for all activities, so that they never write to the same file together
  private static final ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "AppUpdater"));
  private static @Nullable Releases releases;
  private static long lastAttemptTime;

  private final BaseActivity context;
  private final ReferenceList<Listener> listeners;

  private boolean updateOffered;
  private long bytesDownloaded, lastProgressTime;
  private @Nullable Release release;

  @State
  private int state = State.NONE;

  public AppUpdater (BaseActivity context) {
    this.context = context;
    this.listeners = new ReferenceList<>();
  }

  public static boolean isAvailable () {
    return !BuildConfig.RELEASE_FILE_SUFFIX.isEmpty() && Releases.addressOf(BuildConfig.DOWNLOAD_URL) != null;
  }

  private static synchronized Releases releases () {
    if (releases == null) {
      // Installers before Android 7 can't read content:// links
      File parent = Build.VERSION.SDK_INT < Build.VERSION_CODES.N ? AppContext.get().getExternalFilesDir(null) : null;
      File directory = new File(parent != null ? parent : AppContext.get().getFilesDir(), "updates");
      releases = new Releases(Releases.addressOf(BuildConfig.DOWNLOAD_URL), BuildConfig.RELEASE_FILE_SUFFIX, directory);
    }
    return releases;
  }

  @State
  public int state () {
    return state;
  }

  public long totalBytesToDownload () {
    return release != null ? release.getSize() : 0;
  }

  public long bytesDownloaded () {
    return bytesDownloaded;
  }

  public void addListener (Listener listener) {
    listeners.add(listener);
  }

  public void removeListener (Listener listener) {
    listeners.remove(listener);
  }

  public void checkForUpdates () {
    checkForUpdates(false);
  }

  public void checkForUpdates (boolean byUser) {
    if (!isAvailable()) {
      return;
    }
    if (!byUser && Settings.instance().getAutoUpdateMode() == Settings.AUTO_UPDATE_MODE_NEVER) {
      return;
    }
    if (state == State.AVAILABLE) {
      offerUpdate();
    }
    if (state != State.NONE) {
      return;
    }
    final Releases releases = releases();
    if (!byUser) {
      long sinceCheck = System.currentTimeMillis() - Settings.instance().getLastUpdateCheckTime();
      boolean isRecent = sinceCheck >= 0 && sinceCheck < CHECK_INTERVAL_MS && !releases.hasFiles();
      boolean isRetry = lastAttemptTime != 0 && SystemClock.elapsedRealtime() - lastAttemptTime < RETRY_INTERVAL_MS;
      if (isRecent || isRetry) {
        return;
      }
    }
    lastAttemptTime = SystemClock.elapsedRealtime();
    setState(State.CHECKING);
    executor.execute(() -> {
      try {
        Release found = releases.newer(BuildConfig.ORIGINAL_VERSION_NAME);
        // Also deletes the file of the version that has just been installed
        releases.clean(found);
        boolean isReady = found != null && releases.isReady(found);
        long downloaded = found != null ? releases.downloaded(found) : 0;
        UI.post(() -> {
          Settings.instance().setLastUpdateCheckTime(System.currentTimeMillis());
          this.release = found;
          this.bytesDownloaded = downloaded;
          if (found == null) {
            setState(State.NONE);
            if (byUser) {
              UI.showToast(R.string.NoAppUpdates, Toast.LENGTH_SHORT);
            }
          } else if (isReady) {
            setState(State.READY_TO_INSTALL);
          } else {
            setState(State.AVAILABLE);
            if (!byUser) { // Otherwise the button to download it is before the eyes
              offerUpdate();
            }
          }
        });
      } catch (IOException | RuntimeException e) {
        Log.w("Unable to check for updates", e);
        UI.post(() -> {
          setState(State.NONE);
          if (byUser) {
            UI.showToast(Lang.getString(R.string.AppUpdateCheckFailed, describe(e)), Toast.LENGTH_LONG);
          }
        });
      }
    });
  }

  private static String describe (Exception e) {
    return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
  }

  public static AppInstallationUtil.PublicMarketUrls publicMarketUrls () {
    return new AppInstallationUtil.PublicMarketUrls(
      BuildConfig.DOWNLOAD_URL,
      BuildConfig.GOOGLE_PLAY_URL,
      BuildConfig.GALAXY_STORE_URL,
      BuildConfig.HUAWEI_APPGALLERY_URL,
      BuildConfig.AMAZON_APPSTORE_URL
    );
  }

  public static AppInstallationUtil.DownloadUrl getDownloadUrl (@Nullable String serverSuggestedDownloadUrl) {
    @AppInstallationUtil.InstallerId int installerId = AppInstallationUtil.getInstallerId(AppContext.get());
    AppInstallationUtil.PublicMarketUrls publicMarketUrls = publicMarketUrls();
    return publicMarketUrls.toDownloadUrl(installerId, serverSuggestedDownloadUrl);
  }

  private void setState (@State int state) {
    if (this.state != state) {
      final int oldState = this.state;
      this.state = state;
      for (Listener listener : listeners) {
        listener.onAppUpdateStateChanged(state, oldState, true);
      }
    }
  }

  private void offerUpdate () {
    final Release release = this.release;
    if (updateOffered || release == null) {
      return;
    }
    switch (Settings.instance().getAutoUpdateMode()) {
      case Settings.AUTO_UPDATE_MODE_PROMPT: {
        ViewController<?> c = context.navigation().getCurrentStackItem();
        if (c == null || !c.isFocused()) {
          // The next time the app is opened
          return;
        }
        updateOffered = true;
        ViewController.Options.Builder b = new ViewController.Options.Builder()
          .info(Lang.getMarkdownString(c,
            R.string.AppUpdateAvailableVersionPrompt,
            (target, argStart, argEnd, argIndex, needFakeBold) -> argIndex != 1 ? Lang.boldCreator().onCreateSpan(target, argStart, argEnd, argIndex, needFakeBold) : null,
            Strings.buildSize(release.getSize() - bytesDownloaded), release.getVersion()
          ))
          .item(new ViewController.OptionItem(R.id.btn_update, Lang.getString(R.string.DownloadUpdate), ViewController.OptionColor.BLUE, R.drawable.baseline_system_update_24))
          .item(new ViewController.OptionItem(R.id.btn_releaseNotes, Lang.getString(R.string.AppUpdateChanges), ViewController.OptionColor.NORMAL, R.drawable.baseline_info_24))
          .cancelItem();
        c.showOptions(b.build(), (optionItemView, id) -> {
          if (id == R.id.btn_update) {
            downloadUpdate();
          } else if (id == R.id.btn_releaseNotes) {
            updateOffered = false; // Asks again after the person has read them
            UI.openUrl(release.getPage());
          }
          return true;
        });
        break;
      }
      case Settings.AUTO_UPDATE_MODE_ALWAYS: {
        downloadUpdate();
        break;
      }
      case Settings.AUTO_UPDATE_MODE_WIFI_ONLY: {
        ConnectivityManager manager = (ConnectivityManager) AppContext.get().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (manager != null && !manager.isActiveNetworkMetered()) {
          downloadUpdate();
        }
        break;
      }
      case Settings.AUTO_UPDATE_MODE_NEVER: {
        break;
      }
    }
  }

  public void downloadUpdate () {
    final Release release = this.release;
    if (state != State.AVAILABLE || release == null) {
      return;
    }
    setState(State.DOWNLOADING);
    final Releases releases = releases();
    executor.execute(() -> {
      try {
        releases.download(release, (done, total) -> {
          long now = SystemClock.elapsedRealtime();
          if (now - lastProgressTime >= PROGRESS_INTERVAL_MS) {
            lastProgressTime = now;
            UI.post(() -> onDownloadProgress(done, total));
          }
        });
        if (!canReplaceThisApp(releases.file(release))) {
          releases.clean(null);
          UI.post(() -> {
            UI.showToast(R.string.AppUpdateUnsuitable, Toast.LENGTH_LONG);
            updateOffered = true;
            bytesDownloaded = 0;
            setState(State.AVAILABLE);
          });
          return;
        }
        UI.post(() -> setState(State.READY_TO_INSTALL));
      } catch (Exception e) {
        Log.w("Unable to download the update", e);
        long downloaded = releases.downloaded(release);
        UI.post(() -> {
          UI.showToast(Lang.getString(R.string.AppUpdateDownloadFailed, describe(e)), Toast.LENGTH_LONG);
          bytesDownloaded = downloaded;
          setState(State.AVAILABLE);
        });
      }
    });
  }

  private void onDownloadProgress (long bytesDownloaded, long totalBytesToDownload) {
    if (state != State.DOWNLOADING) {
      return;
    }
    this.bytesDownloaded = bytesDownloaded;
    for (Listener listener : listeners) {
      listener.onAppUpdateDownloadProgress(bytesDownloaded, totalBytesToDownload);
    }
  }

  // The system checks the same and more, but doesn't explain what is wrong
  @SuppressWarnings("deprecation")
  private static boolean canReplaceThisApp (File file) {
    PackageManager manager = AppContext.get().getPackageManager();
    PackageInfo update = manager.getPackageArchiveInfo(file.getPath(), PackageManager.GET_SIGNATURES);
    if (update == null || !BuildConfig.APPLICATION_ID.equals(update.packageName)) {
      return false;
    }
    try {
      PackageInfo installed = manager.getPackageInfo(BuildConfig.APPLICATION_ID, PackageManager.GET_SIGNATURES);
      if (update.versionCode <= installed.versionCode) {
        return false;
      }
      Signature[] expected = installed.signatures, actual = update.signatures;
      // Some versions of Android don't tell signatures of files
      return expected == null || actual == null || actual.length == 0 ||
        new HashSet<>(Arrays.asList(expected)).equals(new HashSet<>(Arrays.asList(actual)));
    } catch (PackageManager.NameNotFoundException e) {
      return false;
    }
  }

  public void installUpdate () {
    final Release release = this.release;
    if (state != State.READY_TO_INSTALL || release == null) {
      return;
    }
    Uri uri = U.contentUriFromFile(releases().file(release));
    if (uri == null) {
      return;
    }
    // Explains by itself how to allow installing apps if it isn't allowed yet
    Intent intent = new Intent(Intent.ACTION_VIEW)
      .setDataAndType(uri, "application/vnd.android.package-archive")
      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    try {
      context.startActivity(intent);
    } catch (RuntimeException e) {
      Log.w("Unable to install the update", e);
      UI.showToast(R.string.NoAppToOpen, Toast.LENGTH_SHORT);
    }
  }
}
