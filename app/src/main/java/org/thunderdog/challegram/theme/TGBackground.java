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
 *
 * File created on 01/04/2017
 */
package org.thunderdog.challegram.theme;

import android.content.SharedPreferences;
import android.graphics.Color;

import androidx.annotation.Nullable;

import org.drinkless.tdlib.TdApi;
import org.thunderdog.challegram.data.TD;
import org.thunderdog.challegram.loader.DoubleImageReceiver;
import org.thunderdog.challegram.loader.ImageFile;
import org.thunderdog.challegram.loader.ImageFileLocal;
import org.thunderdog.challegram.loader.ImagePatternFile;
import org.thunderdog.challegram.telegram.Tdlib;
import org.thunderdog.challegram.tool.Screen;
import org.thunderdog.challegram.tool.Strings;
import org.thunderdog.challegram.unsorted.Settings;

import java.util.Locale;

import me.vkryl.core.ColorUtils;
import me.vkryl.core.StringUtils;
import me.vkryl.leveldb.LevelDB;
import tgx.td.Td;
import tgx.td.TdConstants;

public class TGBackground {
  /** Stands for "pick a photo" while there is nothing to show in its place. */
  public static final String PLACEHOLDER_PATH = "custom";

  private final int accountId;
  private final String name;
  private TdApi.BackgroundType type;
  private final String customPath;
  private final boolean isVector;

  private int legacyWallpaperId;

  private ImageFile target;
  private ImageFile preview;
  private ImageFile miniThumbnail;

  public static TGBackground newBlurredWallpaper (Tdlib tdlib, @Nullable TGBackground base, boolean blurIfSupported) {
    if (base == null) {
      return newEmptyWallpaper(tdlib);
    } else if (base.isCustom()) {
      return base;
    }

    return new TGBackground(tdlib, base.name, makeBlurredBackgroundType(base.type, blurIfSupported), base.isVector, base.legacyWallpaperId);
  }

  public static TdApi.BackgroundType makeBlurredBackgroundType (TdApi.BackgroundType base, boolean isBlurred) {
    TdApi.BackgroundType newType;

    if (base != null && base.getConstructor() == TdApi.BackgroundTypeWallpaper.CONSTRUCTOR) {
      newType = new TdApi.BackgroundTypeWallpaper(isBlurred, ((TdApi.BackgroundTypeWallpaper) base).isMoving);
    } else {
      newType = base;
    }

    return newType;
  }

  public static TGBackground newEmptyWallpaper (Tdlib tdlib) {
    return new TGBackground(tdlib, (String) null);
  }

  /** A wallpaper by its name from a theme file or settings. Nothing is downloaded: unknown names give the default wallpaper. */
  public static TGBackground forName (Tdlib tdlib, String name) {
    TdApi.BackgroundFill fill = LocalWallpaper.parseFill(name);
    if (fill != null) {
      return new TGBackground(tdlib, fill);
    }
    return newLocalWallpaper(tdlib, LocalWallpaper.forAnyName(name));
  }

  private static TGBackground newLocalWallpaper (Tdlib tdlib, LocalWallpaper wallpaper) {
    return new TGBackground(tdlib, wallpaper.name, wallpaper.type(), false, wallpaper.id);
  }

  public static TGBackground newLegacyWallpaper (Tdlib tdlib, int legacyWallpaperId) {
    if (legacyWallpaperId == ID_SOLID_BLUE) {
      return new TGBackground(tdlib, COLOR_SOLID_BLUE, legacyWallpaperId);
    }
    LocalWallpaper wallpaper = LocalWallpaper.forId(legacyWallpaperId);
    return wallpaper != null ? newLocalWallpaper(tdlib, wallpaper) : null;
  }

  public static TGBackground[] newGradients (Tdlib tdlib) {
    TGBackground[] result = new TGBackground[LocalWallpaper.GRADIENTS.length];
    for (int i = 0; i < result.length; i++) {
      result[i] = new TGBackground(tdlib, LocalWallpaper.GRADIENTS[i]);
    }
    return result;
  }

  private TGBackground (Tdlib tdlib, TdApi.BackgroundFill fill) {
    this(tdlib, getNameForFill(fill), new TdApi.BackgroundTypeFill(fill), false, resolveLegacyWallpaperId(null, new TdApi.BackgroundTypeFill(fill)));
  }

  public TGBackground (Tdlib tdlib, @Nullable String localPath) {
    this.accountId = tdlib.id();
    this.name = null;
    this.type = null;
    this.legacyWallpaperId = 0;
    this.customPath = localPath;
    this.isVector = false;
    if (!StringUtils.isEmpty(localPath) && !PLACEHOLDER_PATH.equals(localPath)) {
      setTarget(new ImageFileLocal(localPath), false);
      ImageFileLocal preview = new ImageFileLocal(localPath);
      preview.setSize(Screen.dp(105f));
      setPreview(preview);
    }
  }

  private TGBackground (Tdlib tdlib, String name, TdApi.BackgroundType type, boolean isVector, int legacyWallpaperId) {
    this.accountId = tdlib.id();
    this.name = name;
    this.type = type;
    this.customPath = null;
    this.isVector = isVector;
    this.legacyWallpaperId = legacyWallpaperId;

    LocalWallpaper wallpaper = isPattern() ? LocalWallpaper.forName(name) : null;
    if (wallpaper != null) {
      setTarget(new ImagePatternFile(wallpaper.pattern, Screen.dp(280f)), false);
      setPreview(new ImagePatternFile(wallpaper.pattern, Screen.dp(140f)));
    }
  }

  public TGBackground (Tdlib tdlib, int solidColor) {
    this(tdlib, solidColor, resolveLegacyWallpaperId(solidColor));
  }

  private TGBackground (Tdlib tdlib, int solidColor, int legacyWallpaperId) {
    this(tdlib, getNameForColor(solidColor), new TdApi.BackgroundTypeFill(new TdApi.BackgroundFillSolid(solidColor)), false, legacyWallpaperId);
  }

  public TGBackground (Tdlib tdlib, TdApi.Background background) {
    this(tdlib, background, isBlurred(background.type));
  }

  public TGBackground (Tdlib tdlib, TdApi.Background background, boolean blur) {
    this.accountId = tdlib.id();
    this.name = background.name;
    this.type = background.type;
    this.customPath = null;
    this.isVector = background.document != null && TdConstants.BACKGROUND_PATTERN_MIME_TYPE.equals(background.document.mimeType);
    this.legacyWallpaperId = resolveLegacyWallpaperId(background.name, background.type);

    switch (type.getConstructor()) {
      case TdApi.BackgroundTypePattern.CONSTRUCTOR:
      case TdApi.BackgroundTypeWallpaper.CONSTRUCTOR: {
        if (background.document != null) {
          setTarget(new ImageFile(tdlib, background.document.document), blur);
          if (background.document.thumbnail != null)
            setPreview(TD.toImageFile(tdlib, background.document.thumbnail));
          if (background.document.minithumbnail != null)
            setMiniThumbnail(new ImageFileLocal(background.document.minithumbnail));
        }
        break;
      }
      case TdApi.BackgroundTypeFill.CONSTRUCTOR:
        // Nothing to do
        break;
    }
  }

  public static int getDefaultWallpaperId (final @ThemeId int themeId) {
    switch (themeId) {
      case ThemeId.TEMPORARY:
      case ThemeId.CUSTOM:
      case ThemeId.NONE:
        break;

      case ThemeId.BLACK_WHITE:
      case ThemeId.NIGHT_BLACK:
      case ThemeId.NIGHT_BLUE:
        return 0; // Disabled by default

      case ThemeId.BLUE:
      case ThemeId.CLASSIC:
      case ThemeId.CYAN:
      case ThemeId.WHITE_BLACK:
        return ID_CATS_BLUE;
      case ThemeId.GREEN:
        return ID_CATS_GREEN;
      case ThemeId.PINK:
        return ID_CATS_PINK;
      case ThemeId.RED:
      case ThemeId.ORANGE:
        return ID_CATS_BEIGE;
    }
    throw Theme.newError(themeId, "themeId");
  }

  private void setTarget (ImageFile target, boolean blur) {
    this.target = target;
    if (target != null) {
      target.setNeedPalette(true);
      target.setForceArgb8888();
      if (isVector) {
        target.setIsVector();
      }
      if (isPattern()) {
        target.setScaleType(ImageFile.CENTER_REPEAT);
        target.setSize(Screen.widestSide());
      } else {
        target.setScaleType(ImageFile.CENTER_CROP);
        if (blur) {
          target.setSize(160);
          target.setNeedBlur();
        } else {
          target.setSize(Math.min(1480, Screen.widestSide()));
          target.setNoBlur();
        }
      }
    }
  }

  private void setPreview (ImageFile preview) {
    this.preview = preview;
    if (preview != null) {
      preview.setNeedPalette(true);
      preview.setScaleType(isPattern() ? ImageFile.CENTER_REPEAT : ImageFile.CENTER_CROP);
      // preview.setSize(Screen.dp(90f));
    }
  }

  private void setMiniThumbnail (ImageFile miniThumbnail) {
    this.miniThumbnail = miniThumbnail;
    if (miniThumbnail != null) {
      miniThumbnail.setScaleType(ImageFile.CENTER_CROP);
      // miniThumbnail.setSize(Screen.dp(90f));
    }
  }

  public boolean isEmpty () {
    return StringUtils.isEmpty(name) && StringUtils.isEmpty(customPath);
  }

  public static boolean compare (TGBackground a, TGBackground b) {
    return compare(a, b, true);
  }

  public static boolean compare (TGBackground a, TGBackground b, boolean ignoreAdditionalInfo) {
    if ((a == null || a.isEmpty()) && (b == null || b.isEmpty()))
      return true;
    if (a == null || b == null || a.isEmpty() != b.isEmpty() || a.isCustom() != b.isCustom() || !Td.equalsTo(a.type, b.type, true))
      return false;
    if (!ignoreAdditionalInfo && isBlurred(a.type) != isBlurred(b.type))
      return false;
    if (a.isCustom())
      return StringUtils.equalsOrBothEmpty(a.getCustomPath(), b.getCustomPath());
    return StringUtils.equalsOrBothEmpty(a.getName(), b.getName());
  }

  public ImageFile getPreview (boolean mini) {
    return mini ? miniThumbnail : preview != null ? preview : target;
  }

  public String getName () {
    return name;
  }

  public boolean isFill () {
    return type != null && type.getConstructor() == TdApi.BackgroundTypeFill.CONSTRUCTOR;
  }

  public boolean isFillSolid () {
    return isFill() && ((TdApi.BackgroundTypeFill) type).fill.getConstructor() == TdApi.BackgroundFillSolid.CONSTRUCTOR;
  }

  public boolean isFillGradient () {
    return isFill() && ((TdApi.BackgroundTypeFill) type).fill.getConstructor() == TdApi.BackgroundFillGradient.CONSTRUCTOR;
  }

  public boolean isFillFreeformGradient () {
    return isFill() && ((TdApi.BackgroundTypeFill) type).fill.getConstructor() == TdApi.BackgroundFillFreeformGradient.CONSTRUCTOR;
  }

  public boolean isPattern () {
    return type != null && type.getConstructor() == TdApi.BackgroundTypePattern.CONSTRUCTOR;
  }

  public boolean isWallpaper () {
    return type != null && type.getConstructor() == TdApi.BackgroundTypeWallpaper.CONSTRUCTOR;
  }

  public boolean isPatternBackgroundGradient () {
    return isPattern() && ((TdApi.BackgroundTypePattern) type).fill.getConstructor() == TdApi.BackgroundFillGradient.CONSTRUCTOR;
  }

  public boolean isPatternBackgroundFreeformGradient () {
    return isPattern() && ((TdApi.BackgroundTypePattern) type).fill.getConstructor() == TdApi.BackgroundFillFreeformGradient.CONSTRUCTOR;
  }

  public void setLegacyWallpaperId (int wallpaperId) {
    this.legacyWallpaperId = wallpaperId;
  }

  public int getLegacyWallpaperId () {
    return legacyWallpaperId;
  }

  public boolean isLegacy () {
    return legacyWallpaperId != 0;
  }

  public boolean isCat () {
    return legacyWallpaperId != 0 && isCatId(legacyWallpaperId);
  }

  public boolean isBuiltIn () {
    return legacyWallpaperId == ID_CATS_BLUE;
  }

  public boolean isCustom () {
    return !StringUtils.isEmpty(customPath);
  }

  public TdApi.BackgroundType getType() {
    return type;
  }

  public boolean isNetwork() {
    return !isCustom() && name != null;
  }

  public String getCustomPath () {
    return customPath;
  }

  private static int getBackgroundColor (TdApi.BackgroundFill fill, int defaultColor) {
    switch (fill.getConstructor()) {
      case TdApi.BackgroundFillGradient.CONSTRUCTOR: {
        TdApi.BackgroundFillGradient gradient = (TdApi.BackgroundFillGradient) fill;
        return ColorUtils.fromToArgb(ColorUtils.color(255, gradient.topColor), ColorUtils.color(255, gradient.bottomColor), .5f);
      }
      case TdApi.BackgroundFillFreeformGradient.CONSTRUCTOR:
        // There can't be less then 2 colors in freeform gradient
        TdApi.BackgroundFillFreeformGradient gradient = (TdApi.BackgroundFillFreeformGradient) fill;
        return ColorUtils.color(255, gradient.colors.length >= 3 ? gradient.colors[2] : gradient.colors[1]);
      case TdApi.BackgroundFillSolid.CONSTRUCTOR:
        return ColorUtils.color(255, ((TdApi.BackgroundFillSolid) fill).color);
    }
    return defaultColor;
  }

  public int getBackgroundColor () {
    return getBackgroundColor(Color.TRANSPARENT);
  }

  public int getBackgroundColor (int defaultColor) {
    if (type != null) {
      switch (type.getConstructor()) {
        case TdApi.BackgroundTypeFill.CONSTRUCTOR:
          return getBackgroundColor(((TdApi.BackgroundTypeFill) type).fill, defaultColor);
        case TdApi.BackgroundTypePattern.CONSTRUCTOR:
          return getBackgroundColor(((TdApi.BackgroundTypePattern) type).fill, defaultColor);
        case TdApi.BackgroundTypeWallpaper.CONSTRUCTOR:
          break;
      }
    }
    return defaultColor;
  }

  public int getTopColor () {
    if (isFillGradient()) {
      return ((TdApi.BackgroundFillGradient) ((TdApi.BackgroundTypeFill) type).fill).topColor;
    } else if (isPatternBackgroundGradient()) {
      return ((TdApi.BackgroundFillGradient) ((TdApi.BackgroundTypePattern) type).fill).topColor;
    } else if (isFillFreeformGradient()) {
      return ((TdApi.BackgroundFillFreeformGradient) ((TdApi.BackgroundTypeFill) type).fill).colors[0];
    } else if (isPatternBackgroundFreeformGradient()) {
      return ((TdApi.BackgroundFillFreeformGradient) ((TdApi.BackgroundTypePattern) type).fill).colors[0];
    }
    return 0;
  }

  public int[] getFreeformColors () {
    if (isFillFreeformGradient()) {
      return ((TdApi.BackgroundFillFreeformGradient) ((TdApi.BackgroundTypeFill) type).fill).colors;
    } else if (isPatternBackgroundFreeformGradient()) {
      return ((TdApi.BackgroundFillFreeformGradient) ((TdApi.BackgroundTypePattern) type).fill).colors;
    }
    return new int[0];
  }

  public int getBottomColor () {
    if (isFillGradient()) {
      return ((TdApi.BackgroundFillGradient) ((TdApi.BackgroundTypeFill) type).fill).bottomColor;
    } else if (isPatternBackgroundGradient()) {
      return ((TdApi.BackgroundFillGradient) ((TdApi.BackgroundTypePattern) type).fill).bottomColor;
    } else if (isFillFreeformGradient()) {
      int[] colors = ((TdApi.BackgroundFillFreeformGradient) ((TdApi.BackgroundTypeFill) type).fill).colors;
      return colors[colors.length - 1];
    } else if (isPatternBackgroundFreeformGradient()) {
      int[] colors = ((TdApi.BackgroundFillFreeformGradient) ((TdApi.BackgroundTypePattern) type).fill).colors;
      return colors[colors.length - 1];
    }
    return 0;
  }

  public int getRotationAngle () {
    if (isFillGradient()) {
      return ((TdApi.BackgroundFillGradient) ((TdApi.BackgroundTypeFill) type).fill).rotationAngle;
    } else if (isPatternBackgroundGradient()) {
      return ((TdApi.BackgroundFillGradient) ((TdApi.BackgroundTypePattern) type).fill).rotationAngle;
    }
    return 0;
  }

  @Nullable
  private Integer cachedColor;

  public int getPatternColor () {
    if (isPattern()) {
      if (cachedColor == null)
        cachedColor = getPatternColor(((TdApi.BackgroundTypePattern) type).fill);
      return cachedColor;
    }
    return 0;
  }

  public int getSolidOverlayColor () {
    if (isFill()) {
      if (cachedColor == null)
        cachedColor = getPatternColor(((TdApi.BackgroundTypeFill) type).fill);
      return cachedColor;
    }
    return 0;
  }

  public float getPatternIntensity () {
    if (isPattern()) {
      return Math.abs(((TdApi.BackgroundTypePattern) type).intensity) / 100f;
    } else {
      return 1f;
    }
  }

  public boolean isMoving () {
    if (type != null) {
      switch (type.getConstructor()) {
        case TdApi.BackgroundTypeFill.CONSTRUCTOR:
          break;
        case TdApi.BackgroundTypePattern.CONSTRUCTOR:
          return ((TdApi.BackgroundTypePattern) type).isMoving;
        case TdApi.BackgroundTypeWallpaper.CONSTRUCTOR:
          return ((TdApi.BackgroundTypeWallpaper) type).isMoving;
      }
    }
    return false;
  }

  public boolean isBlurred () {
    return isBlurred(type);
  }

  public static boolean isBlurred (TdApi.BackgroundType type) {
    return type != null && type.getConstructor() == TdApi.BackgroundTypeWallpaper.CONSTRUCTOR && ((TdApi.BackgroundTypeWallpaper) type).isBlurred;
  }

  public void requestFiles (DoubleImageReceiver receiver, boolean needPreview) {
    if (target != null) {
      receiver.requestFile(needPreview ? this.preview : null, target);
    } else {
      receiver.requestFile(null, null);
    }
  }

  private static final int BACKGROUND_TYPE_FILL = 1;
  private static final int BACKGROUND_TYPE_WALLPAPER = 2;
  private static final int BACKGROUND_TYPE_PATTERN = 3;
  private static final int BACKGROUND_TYPE_CHAT_THEME = 4;

  private static final int FILL_TYPE_SOLID = 1;
  private static final int FILL_TYPE_GRADIENT = 2;
  private static final int FILL_TYPE_FREEFORM_GRADIENT = 3;

  private static void putFill (SharedPreferences.Editor editor, String key, TdApi.BackgroundFill fill) {
    switch (fill.getConstructor()) {
      case TdApi.BackgroundFillSolid.CONSTRUCTOR: {
        editor.putInt(key + "_fill", FILL_TYPE_SOLID);

        TdApi.BackgroundFillSolid solid = (TdApi.BackgroundFillSolid) fill;
        editor.putInt(key + "_color", solid.color);

        editor
          .remove(key + "_color_top")
          .remove(key + "_color_bottom")
          .remove(key + "_colors")
          .remove(key + "_rotation_angle");
        break;
      }
      case TdApi.BackgroundFillGradient.CONSTRUCTOR: {
        editor.putInt(key + "_fill", FILL_TYPE_GRADIENT);

        TdApi.BackgroundFillGradient gradient = (TdApi.BackgroundFillGradient) fill;
        editor.putInt(key + "_color_top", gradient.topColor);
        editor.putInt(key + "_color_bottom", gradient.bottomColor);
        editor.putInt(key + "_rotation_angle", gradient.rotationAngle);

        editor
          .remove(key + "_color")
          .remove(key + "_colors");
        break;
      }
      case TdApi.BackgroundFillFreeformGradient.CONSTRUCTOR: {
        editor.putInt(key + "_fill", FILL_TYPE_FREEFORM_GRADIENT);

        TdApi.BackgroundFillFreeformGradient gradient = (TdApi.BackgroundFillFreeformGradient) fill;
        ((LevelDB) editor).putIntArray(key + "_colors", gradient.colors);

        editor
          .remove(key + "_color")
          .remove(key + "_color_top")
          .remove(key + "_color_bottom")
          .remove(key + "_rotation_angle");
        break;
      }
      default: {
        Td.assertBackgroundFill_6086fe10();
        throw Td.unsupported(fill);
      }
    }
  }

  public void save (int usageIdentifier) {
    final String key = (accountId != 0 ? "wallpaper_" + accountId : "wallpaper") + Settings.getWallpaperIdentifierSuffix(usageIdentifier);

    SharedPreferences.Editor editor = Settings.instance().edit();

    editor.remove(key + "_remote_id");
    if (isEmpty()) {
      editor.putBoolean(key + "_empty", true);
    } else {
      editor.remove(key + "_empty");
    }
    if (isCustom()) {
      editor.putBoolean(key + "_custom", true).putString(key + "_path", customPath);
    } else {
      editor.remove(key + "_custom").remove(key + "_path");
    }
    if (!StringUtils.isEmpty(name) && !(isFill() && name.equals(getNameForColor(getBackgroundColor())))) {
      editor.putString(key + "_name", name);
    } else {
      editor.remove(key + "_name");
    }
    if (isVector) {
      editor.putBoolean(key + "_vector", true);
    } else {
      editor.remove(key + "_vector");
    }
    if (type != null) {
      switch (type.getConstructor()) {
        case TdApi.BackgroundTypeFill.CONSTRUCTOR: {
          TdApi.BackgroundTypeFill fill = (TdApi.BackgroundTypeFill) type;
          editor
            .putInt(key + "_type", BACKGROUND_TYPE_FILL)
            .remove(key + "_intensity")
            .remove(key + "_moving")
            .remove(key + "_blurred");
          putFill(editor, key, fill.fill);
          break;
        }
        case TdApi.BackgroundTypeWallpaper.CONSTRUCTOR: {
          TdApi.BackgroundTypeWallpaper wallpaper = (TdApi.BackgroundTypeWallpaper) type;
          editor
            .putInt(key + "_type", BACKGROUND_TYPE_WALLPAPER)
            .putBoolean(key + "_moving", wallpaper.isMoving)
            .putBoolean(key + "_blurred", wallpaper.isBlurred)

            .remove(key + "_color")
            .remove(key + "_intensity")
            .remove(key + "_inverted");
          break;
        }
        case TdApi.BackgroundTypePattern.CONSTRUCTOR: {
          TdApi.BackgroundTypePattern pattern = (TdApi.BackgroundTypePattern) type;
          if (pattern.intensity < 0)
            throw new IllegalArgumentException();
          editor
            .putInt(key + "_type", BACKGROUND_TYPE_PATTERN)
            .putInt(key + "_intensity", pattern.intensity)
            .putBoolean(key + "_moving", pattern.isMoving)
            .putBoolean(key + "_inverted", pattern.isInverted)

            .remove(key + "_blurred");
          putFill(editor, key, pattern.fill);
          break;
        }
        case TdApi.BackgroundTypeChatTheme.CONSTRUCTOR: {
          TdApi.BackgroundTypeChatTheme chatTheme = (TdApi.BackgroundTypeChatTheme) type;
          editor.putInt(key + "_type", BACKGROUND_TYPE_CHAT_THEME);
          editor.putString(key + "_theme", chatTheme.themeName);
          break;
        }
        default: {
          Td.assertBackgroundType_eedb1e16();
          throw Td.unsupported(type);
        }
      }
    } else {
      editor
        .remove(key + "_type")
        .remove(key + "_color")
        .remove(key + "_intensity")
        .remove(key + "_inverted")
        .remove(key + "_moving")
        .remove(key + "_blurred")
        .remove(key + "_fill")
        .remove(key + "_color_top")
        .remove(key + "_color_bottom")
        .remove(key + "_colors")
        .remove(key + "_rotation_angle")
        .remove(key + "_theme");
    }
    editor.apply();
  }

  private static TdApi.BackgroundFill restoreFill (SharedPreferences prefs, String key) {
    int fillType = prefs.getInt(key + "_fill", FILL_TYPE_SOLID);
    switch (fillType) {
      case FILL_TYPE_GRADIENT: {
        int topColor = prefs.getInt(key + "_color_top", 0);
        int bottomColor = prefs.getInt(key + "_color_bottom", 0);
        int rotationAngle = prefs.getInt(key + "_rotation_angle", 0);
        return new TdApi.BackgroundFillGradient(topColor, bottomColor, rotationAngle);
      }
      case FILL_TYPE_FREEFORM_GRADIENT: {
        int[] colors = ((LevelDB) prefs).getIntArray(key + "_colors");
        return new TdApi.BackgroundFillFreeformGradient(colors);
      }
      case FILL_TYPE_SOLID:
      default: {
        Td.assertBackgroundFill_6086fe10();
        int color = prefs.getInt(key + "_color", 0);
        return new TdApi.BackgroundFillSolid(color);
      }
    }
  }

  public static TGBackground restore (Tdlib tdlib, int usageIdentifier) {
    final int accountId = tdlib.accountId();
    final String key = (accountId != 0 ? "wallpaper_" + accountId : "wallpaper") + Settings.getWallpaperIdentifierSuffix(usageIdentifier);
    final SharedPreferences prefs = Settings.instance().pmc();
    if (prefs.getBoolean(key + "_empty", false))
      return newEmptyWallpaper(tdlib);
    if (prefs.getBoolean(key + "_custom", false))
      return new TGBackground(tdlib, prefs.getString(key + "_path", null));
    String name = prefs.getString(key + "_name", null);
    boolean isVector = prefs.getBoolean(key + "_vector", false);
    TdApi.BackgroundType type;
    switch (prefs.getInt(key + "_type", 0)) {
      case BACKGROUND_TYPE_FILL: {
        TdApi.BackgroundFill fill = restoreFill(prefs, key);
        type = new TdApi.BackgroundTypeFill(fill);
        if (StringUtils.isEmpty(name)) {
          name = getNameForFill(fill);
        }
        break;
      }
      case BACKGROUND_TYPE_WALLPAPER:
        type = new TdApi.BackgroundTypeWallpaper(prefs.getBoolean(key + "_blurred", false), prefs.getBoolean(key + "_moving", false));
        break;
      case BACKGROUND_TYPE_PATTERN: {
        int intensity = prefs.getInt(key + "_intensity", 0);
        boolean isInverted = intensity < 0 || prefs.getBoolean(key + "_inverted", false);
        type = new TdApi.BackgroundTypePattern(
          restoreFill(prefs, key),
          Math.abs(intensity),
          isInverted,
          prefs.getBoolean(key + "_moving", false)
        );
        break;
      }
      case BACKGROUND_TYPE_CHAT_THEME: {
        String themeName = prefs.getString(key + "_theme", null);
        type = new TdApi.BackgroundTypeChatTheme(themeName);
        break;
      }
      default:
        return null;
    }
    if (type.getConstructor() != TdApi.BackgroundTypeFill.CONSTRUCTOR) {
      return forName(tdlib, name);
    }
    return new TGBackground(tdlib, name, type, isVector, resolveLegacyWallpaperId(name, type));
  }

  public static void migrateLegacyWallpaper (SharedPreferences.Editor editor, String prefix, int legacyWallpaperId, int color, String persistentId) {
    String name = getBackgroundForLegacyWallpaperId(legacyWallpaperId);
    if (!StringUtils.isEmpty(name)) {
      editor.putString(prefix + "_name", name);
      editor.putInt(prefix + "_type", BACKGROUND_TYPE_WALLPAPER);
      if (!StringUtils.isEmpty(persistentId)) {
        editor.putString(prefix + "_remote_id", persistentId);
      }
    } else if (legacyWallpaperId == ID_SOLID_BLUE) {
      // editor.putString(prefix + "_name", getNameForColor(COLOR_SOLID_BLUE));
      editor.putInt(prefix + "_type", BACKGROUND_TYPE_FILL);
      editor.putInt(prefix + "_fill", FILL_TYPE_SOLID);
      editor.putInt(prefix + "_color", getLegacyWallpaperColor(legacyWallpaperId));
    } else if (legacyWallpaperId == -1 && color != 0) {
      editor.putInt(prefix + "_type", BACKGROUND_TYPE_FILL);
      editor.putInt(prefix + "_fill", FILL_TYPE_SOLID);
      editor.putInt(prefix + "_color", color);
    }
  }

  // LEGACY

  static final int ID_SOLID_BLUE = 1000000;
  public static final int ID_CATS_BLUE = 1000001;
  public static final int ID_CATS_PINK = 36;
  public static final int ID_CATS_GREEN = 35;
  private static final int ID_CATS_ORANGE = 33;
  public static final int ID_CATS_BEIGE = 32;
  private static final int ID_BLUE_CIRCLES = 114;
  private static final int ID_GRAY_FOREST = 104;
  private static final int ID_GALAXY = 10;
  private static final int ID_POLYGONS = 5;
  private static final int ID_PAINT = 11;
  private static final int ID_CITY = 107;
  private static final int ID_CITY_BW = 112;

  private static final int COLOR_SOLID_BLUE = 0xd6e4ef;

  public static boolean isCatId (int id) {
    switch (id) {
      case ID_CATS_BLUE:
      case ID_CATS_PINK:
      case ID_CATS_GREEN:
      case ID_CATS_ORANGE:
      case ID_CATS_BEIGE:
        return true;
    }
    return false;
  }

  public static int getScore (int wallpaperId, boolean isDark) {
    if (isDark) {
      switch (wallpaperId) {
        case ID_GRAY_FOREST:
          return 3;
        case ID_CITY:
        case ID_GALAXY:
          return 2;
        case ID_POLYGONS:
        case ID_PAINT:
        case ID_CITY_BW:
          return 1;
      }
      return 0;
    } else {
      switch (wallpaperId) {
        case ID_CATS_BLUE:
          return 1;
        case ID_BLUE_CIRCLES:
          return -2;
      }
      return 0;
    }
  }

  private static float[] RGBtoHSB(int r, int g, int b) {
    float hue, saturation, brightness;
    float[] hsbvals = new float[3];
    int cmax = (r > g) ? r : g;
    if (b > cmax) {
      cmax = b;
    }
    int cmin = (r < g) ? r : g;
    if (b < cmin) {
      cmin = b;
    }

    brightness = ((float) cmax) / 255.0f;
    if (cmax != 0) {
      saturation = ((float) (cmax - cmin)) / ((float) cmax);
    } else {
      saturation = 0;
    }
    if (saturation == 0) {
      hue = 0;
    } else {
      float redc = ((float) (cmax - r)) / ((float) (cmax - cmin));
      float greenc = ((float) (cmax - g)) / ((float) (cmax - cmin));
      float bluec = ((float) (cmax - b)) / ((float) (cmax - cmin));
      if (r == cmax) {
        hue = bluec - greenc;
      } else if (g == cmax) {
        hue = 2.0f + redc - bluec;
      } else {
        hue = 4.0f + greenc - redc;
      }
      hue = hue / 6.0f;
      if (hue < 0) {
        hue = hue + 1.0f;
      }
    }
    hsbvals[0] = hue;
    hsbvals[1] = saturation;
    hsbvals[2] = brightness;
    return hsbvals;
  }

  private static int HSBtoRGB(float hue, float saturation, float brightness) {
    int r = 0, g = 0, b = 0;
    if (saturation == 0) {
      r = g = b = (int) (brightness * 255.0f + 0.5f);
    } else {
      float h = (hue - (float) Math.floor(hue)) * 6.0f;
      float f = h - (float) java.lang.Math.floor(h);
      float p = brightness * (1.0f - saturation);
      float q = brightness * (1.0f - saturation * f);
      float t = brightness * (1.0f - (saturation * (1.0f - f)));
      switch ((int) h) {
        case 0:
          r = (int) (brightness * 255.0f + 0.5f);
          g = (int) (t * 255.0f + 0.5f);
          b = (int) (p * 255.0f + 0.5f);
          break;
        case 1:
          r = (int) (q * 255.0f + 0.5f);
          g = (int) (brightness * 255.0f + 0.5f);
          b = (int) (p * 255.0f + 0.5f);
          break;
        case 2:
          r = (int) (p * 255.0f + 0.5f);
          g = (int) (brightness * 255.0f + 0.5f);
          b = (int) (t * 255.0f + 0.5f);
          break;
        case 3:
          r = (int) (p * 255.0f + 0.5f);
          g = (int) (q * 255.0f + 0.5f);
          b = (int) (brightness * 255.0f + 0.5f);
          break;
        case 4:
          r = (int) (t * 255.0f + 0.5f);
          g = (int) (p * 255.0f + 0.5f);
          b = (int) (brightness * 255.0f + 0.5f);
          break;
        case 5:
          r = (int) (brightness * 255.0f + 0.5f);
          g = (int) (p * 255.0f + 0.5f);
          b = (int) (q * 255.0f + 0.5f);
          break;
      }
    }
    return 0xff000000 | ((r & 0xff) << 16) | ((g & 0xff) << 8) | (b & 0xff);
  }

  private static int getPatternColor (TdApi.BackgroundFill fill) {
    switch (fill.getConstructor()) {
      case TdApi.BackgroundFillSolid.CONSTRUCTOR:
        return getPatternColor(((TdApi.BackgroundFillSolid) fill).color);
      case TdApi.BackgroundFillGradient.CONSTRUCTOR: {
        TdApi.BackgroundFillGradient gradient = (TdApi.BackgroundFillGradient) fill;
        return getPatternColor(getCenterColor(ColorUtils.color(255, gradient.topColor), ColorUtils.color(255, gradient.bottomColor)));
      }
      case TdApi.BackgroundFillFreeformGradient.CONSTRUCTOR: {
        return getPatternColorFreeform((TdApi.BackgroundFillFreeformGradient) fill);
      }
      default: {
        Td.assertBackgroundFill_6086fe10();
        throw Td.unsupported(fill);
      }
    }
  }

  private static int getPatternColorFreeform (TdApi.BackgroundFillFreeformGradient gradient) {
    int centerColor = getCenterFreeformColor(gradient);
    float[] hsb = RGBtoHSB(Color.red(centerColor), Color.green(centerColor), Color.blue(centerColor));

    if (hsb[2] < 0.3f) {
      return getPatternColor(centerColor);
    } else {
      return (getPatternColor(centerColor) & 0x00ffffff) | 0x64000000;
    }
  }

  private static int getCenterFreeformColor (TdApi.BackgroundFillFreeformGradient gradient) {
    int initialCenter = getCenterColor(ColorUtils.color(255, gradient.colors[0]), ColorUtils.color(255, gradient.colors[1]));

    if (gradient.colors.length >= 2) {
      for (int i = 2; i < gradient.colors.length; i++) {
        initialCenter = getCenterColor(initialCenter, ColorUtils.color(255, gradient.colors[i]));
      }
    }

    return initialCenter;
  }

  private static int getCenterColor (int first, int second) {
    return ColorUtils.fromToArgb(first, second, 0.5f);
  }

  private static int getPatternColor (int color) {
    float[] hsb = RGBtoHSB(Color.red(color), Color.green(color), Color.blue(color));
    if (hsb[1] > 0.0f || (hsb[2] < 1.0f && hsb[2] > 0.0f)) {
      hsb[1] = Math.min(1.0f, hsb[1] + 0.05f + 0.1f * (1.0f - hsb[1]));
    }
    if (hsb[2] > 0.5f) {
      hsb[2] = Math.max(0.0f, hsb[2] * 0.65f);
    } else {
      hsb[2] = Math.max(0.0f, Math.min(1.0f, 1.0f - hsb[2] * 0.65f));
    }
    return HSBtoRGB(hsb[0], hsb[1], hsb[2]) & 0x66ffffff;
  }

  private static int getPatternSideColor (int color) {
    float[] hsb = RGBtoHSB(Color.red(color), Color.green(color), Color.blue(color));
    hsb[1] = Math.min(1.0f, hsb[1] + 0.05f);
    if (hsb[2] > 0.5f) {
      hsb[2] = Math.max(0.0f, hsb[2] * 0.90f);
    } else{
      hsb[2] = Math.max(0.0f, hsb[2] * 0.90f);
    }
    return HSBtoRGB(hsb[0], hsb[1], hsb[2]) | 0xff000000;
  }

  // Wallpaper to Background API conversion

  public static int[] getLegacyWallpaperIds () {
    int[] ids = new int[LocalWallpaper.ALL.length + 1];
    for (int i = 0; i < LocalWallpaper.ALL.length; i++) {
      ids[i] = LocalWallpaper.ALL[i].id;
    }
    ids[ids.length - 1] = ID_SOLID_BLUE;
    return ids;
  }

  public static int getLegacyWallpaperColor (int legacyWallpaperId) {
    switch (legacyWallpaperId) {
      case 19:
      case 109:
        return 0x403003;
      case ID_SOLID_BLUE:
        return COLOR_SOLID_BLUE;
      case ID_CATS_BLUE:
      case 103:
        return 0xc3259;
    }
    return 0;
  }

  public static int resolveLegacyWallpaperId (int solidColor) {
    return (solidColor & 0xffffff) == COLOR_SOLID_BLUE ? ID_SOLID_BLUE : 0;
  }

  public static int resolveLegacyWallpaperId (String name, TdApi.BackgroundType type) {
    if (type != null) {
      switch (type.getConstructor()) {
        case TdApi.BackgroundTypeFill.CONSTRUCTOR: {
          TdApi.BackgroundFill fill = ((TdApi.BackgroundTypeFill) type).fill;
          if (fill.getConstructor() == TdApi.BackgroundFillSolid.CONSTRUCTOR) {
            return resolveLegacyWallpaperId(((TdApi.BackgroundFillSolid) fill).color);
          }
          return 0;
        }
      }
    }
    LocalWallpaper wallpaper = LocalWallpaper.forName(name);
    return wallpaper != null ? wallpaper.id : 0;
  }

  public static int getLegacyOverlayColor (int legacyWallpaperId, int defaultColor) {
    switch (legacyWallpaperId) {
      case ID_SOLID_BLUE: // solid blue
      case ID_CATS_BLUE: // cats
        return Theme.getColorFast(ColorId.wp_cats);
      case ID_BLUE_CIRCLES:
        return Theme.getColorFast(ColorId.wp_circlesBlue);
      case ID_CATS_PINK: // pink cats
        return Theme.getColorFast(ColorId.wp_catsPink);
      case ID_CATS_GREEN: // green cats
        return Theme.getColorFast(ColorId.wp_catsGreen);
      case ID_CATS_ORANGE: // orange cats
        return Theme.getColorFast(ColorId.wp_catsOrange);
      case ID_CATS_BEIGE: // beige cats
        return Theme.getColorFast(ColorId.wp_catsBeige);
    }
    int legacyColor = getLegacyWallpaperColor(legacyWallpaperId);
    if ((legacyColor & 0xffffff) != 0)
      return ColorUtils.color((int) (255f * .2f), legacyColor);
    return defaultColor;
  }

  private static String colorName (int color) {
    return Strings.getHexColor(ColorUtils.color(255, color), false).substring(1).toLowerCase(Locale.ROOT);
  }

  public static String getNameForColor (int color) {
    return colorName(color);
  }

  public static String getNameForColor (int topColor, int bottomColor, int rotationAngle) {
    return colorName(topColor) + "-" + colorName(bottomColor) + (rotationAngle != 0 ? "?rotation=" + rotationAngle : "");
  }

  public static String getNameForColor (int[] colors) {
    StringBuilder builder = new StringBuilder();

    for (int i = 0; i < colors.length; i++) {
      builder.append(colorName(colors[i]));
      if (i != colors.length - 1) builder.append("~");
    }

    return builder.toString();
  }

  public static String getNameForFill (TdApi.BackgroundFill fill) {
    switch (fill.getConstructor()) {
      case TdApi.BackgroundFillSolid.CONSTRUCTOR:
        return getNameForColor(((TdApi.BackgroundFillSolid) fill).color);
      case TdApi.BackgroundFillGradient.CONSTRUCTOR: {
        TdApi.BackgroundFillGradient gradient = (TdApi.BackgroundFillGradient) fill;
        return getNameForColor(gradient.topColor, gradient.bottomColor, gradient.rotationAngle);
      }
      case TdApi.BackgroundFillFreeformGradient.CONSTRUCTOR: {
        TdApi.BackgroundFillFreeformGradient gradient = (TdApi.BackgroundFillFreeformGradient) fill;
        return getNameForColor(gradient.colors);
      }
      default: {
        Td.assertBackgroundFill_6086fe10();
        throw Td.unsupported(fill);
      }
    }
  }

  public static @Nullable String getBackgroundForLegacyWallpaperId (int wallpaperId) {
    LocalWallpaper wallpaper = LocalWallpaper.forId(wallpaperId);
    return wallpaper != null ? wallpaper.name : null;
  }
}
