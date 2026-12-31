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
package org.thunderdog.challegram.loader;

import android.graphics.Bitmap;

import org.thunderdog.challegram.theme.LocalWallpaper;

/** A seamless tile of a built-in wallpaper. It is drawn on demand, there is no file behind it. */
public class ImagePatternFile extends ImageFileLocal {
  private final @LocalWallpaper.Pattern int pattern;
  private final int tileSize;

  public ImagePatternFile (@LocalWallpaper.Pattern int pattern, int tileSize) {
    super("jabberx-pattern:" + pattern + ":" + tileSize);
    this.pattern = pattern;
    this.tileSize = tileSize;
  }

  public Bitmap draw () {
    return LocalWallpaper.drawTile(pattern, tileSize);
  }
}
