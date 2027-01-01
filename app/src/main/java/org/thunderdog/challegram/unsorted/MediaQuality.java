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
package org.thunderdog.challegram.unsorted;

import androidx.annotation.Nullable;

import org.drinkless.tdlib.TdApi;
import org.thunderdog.challegram.R;
import org.thunderdog.challegram.U;
import org.thunderdog.challegram.core.Lang;
import org.thunderdog.challegram.filegen.PhotoGenerationInfo;
import org.thunderdog.challegram.navigation.ViewController;
import org.thunderdog.challegram.theme.ThemeDelegate;
import org.thunderdog.challegram.tool.Strings;
import org.thunderdog.challegram.util.OptionDelegate;

import java.util.List;

import me.vkryl.core.lambda.RunnableInt;

/**
 * Quality of sent photos and videos, and how to fit them into the limit of the server.
 * Fitting is based on the one of Homin (Blackflexxy, GPL-3.0).
 */
public final class MediaQuality {
  private MediaQuality () { }

  /** Larger than any photo, so it isn't scaled. */
  public static final int ORIGINAL = 100000;
  private static final int[] PHOTO_SIZES = {PhotoGenerationInfo.SIZE_LIMIT, 2560, 4096, ORIGINAL};

  public static String photoName () {
    return photoName(Settings.instance().getPhotoSizeLimit());
  }

  private static String photoName (int size) {
    return size == ORIGINAL ? Lang.getString(R.string.QualityOriginal) : Lang.getString(R.string.QualityPixels, size);
  }

  public static String videoName () {
    return videoName(Settings.instance().getPreferredVideoLimit());
  }

  private static String videoName (Settings.VideoLimit limit) {
    return limit.size.isUnlimited() ? Lang.getString(R.string.QualityOriginal) : (limit.size.isDefault() ? 480 : limit.size.minorSize) + "p";
  }

  /** Photos are sent in the chosen size, while avatars keep the usual one. */
  public static TdApi.InputFileGenerated forMessage (TdApi.InputFileGenerated file) {
    final int limit = Settings.instance().getPhotoSizeLimit();
    if (limit != PhotoGenerationInfo.SIZE_LIMIT) {
      file.conversion = PhotoGenerationInfo.editResolutionLimit(file.conversion, limit);
    }
    return file;
  }

  private static String hint (ViewController<?> c, int res) {
    final long limit = c.tdlib().uploadSizeMax();
    return limit > 0 ? Lang.getString(res) + "\n" + Lang.getString(R.string.QualityServerLimit, Strings.buildSize(limit)) : Lang.getString(res);
  }

  private static void show (ViewController<?> c, CharSequence title, String[] names, int selected, @Nullable ThemeDelegate theme, RunnableInt act) {
    final int[] ids = {R.id.btn_quality1, R.id.btn_quality2, R.id.btn_quality3, R.id.btn_quality4, R.id.btn_quality5, R.id.btn_quality6, R.id.btn_quality7, R.id.btn_quality8, R.id.btn_quality9};
    final int count = Math.min(names.length, ids.length);
    final int[] shown = new int[count], colors = new int[count];
    final String[] titles = new String[count];
    for (int i = 0; i < count; i++) {
      shown[i] = ids[i];
      titles[i] = names[i];
      colors[i] = i == selected ? ViewController.OptionColor.BLUE : ViewController.OptionColor.NORMAL;
    }
    final OptionDelegate delegate = (itemView, id) -> {
      for (int i = 0; i < count; i++) {
        if (shown[i] == id) {
          act.runWithInt(i);
        }
      }
      return true;
    };
    c.showOptions(title, shown, titles, colors, null, delegate, theme);
  }

  public static void choosePhoto (ViewController<?> c, @Nullable ThemeDelegate theme, Runnable after) {
    final String[] names = new String[PHOTO_SIZES.length];
    int selected = -1;
    for (int i = 0; i < names.length; i++) {
      names[i] = photoName(PHOTO_SIZES[i]);
      if (PHOTO_SIZES[i] == Settings.instance().getPhotoSizeLimit()) {
        selected = i;
      }
    }
    show(c, hint(c, R.string.PhotoQualityHint), names, selected, theme, i -> {
      Settings.instance().setPhotoSizeLimit(PHOTO_SIZES[i]);
      after.run();
    });
  }

  public static void chooseVideo (ViewController<?> c, Runnable after) {
    final List<Settings.VideoLimit> limits = Settings.instance().videoLimits();
    final String current = videoName();
    final String[] names = new String[limits.size()];
    int selected = -1;
    for (int i = 0; i < names.length; i++) {
      names[i] = videoName(limits.get(i));
      if (names[i].equals(current)) {
        selected = i;
      }
    }
    show(c, hint(c, R.string.VideoQualityHint), names, selected, null, i -> {
      Settings.instance().setPreferredVideoLimit(new Settings.VideoLimit(limits.get(i)));
      after.run();
    });
  }

  /**
   * @param limit how many bytes the server accepts
   * @return bitrate for a video of this duration to fit, 0 if it fits already
   */
  public static long fittingBitrate (long limit, long durationMs, boolean hasAudio, long expectedBitrate) {
    if (limit <= 0 || durationMs <= 0) {
      return 0;
    }
    // Encoders aren't exact, so a part is left for that
    final long max = (long) (limit * 0.9 * 8 * 1000 / durationMs) - (hasAudio ? 192_000 : 0);
    return expectedBitrate > max ? Math.max(100_000, max) : 0;
  }

  /** Many pixels with a low bitrate look worse than fewer ones. */
  public static Settings.VideoSize fittingSize (long bitrate, int frameRate) {
    Settings.VideoSize fitting = null;
    for (Settings.VideoLimit limit : Settings.instance().videoLimits()) {
      if (fitting == null || (double) limit.size.majorSize * limit.size.minorSize * frameRate * Settings.VideoLimit.BITRATE_SCALE * 0.4 <= bitrate) {
        fitting = limit.size;
      }
    }
    return fitting;
  }
}
