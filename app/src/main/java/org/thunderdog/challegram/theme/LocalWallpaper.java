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
package org.thunderdog.challegram.theme;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;

import androidx.annotation.IntDef;
import androidx.annotation.Nullable;

import org.drinkless.tdlib.TdApi;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

import me.vkryl.core.StringUtils;

/** Wallpapers that are a part of the app: nothing is ever downloaded for them. */
public final class LocalWallpaper {
  @Retention(RetentionPolicy.SOURCE)
  @IntDef({CATS, BUBBLES, WAVES, HEXAGONS, TRIANGLES, LEAVES, STARS, SCALES, DOTS})
  public @interface Pattern { }
  public static final int CATS = 0, BUBBLES = 1, WAVES = 2, HEXAGONS = 3, TRIANGLES = 4, LEAVES = 5, STARS = 6, SCALES = 7, DOTS = 8;

  /** Same number as in theme files, so that themes made for Telegram X get the closest wallpaper. */
  public final int id;
  public final String name;
  public final @Pattern int pattern;
  private final int intensity;
  private final int[] colors;

  private LocalWallpaper (int id, String name, @Pattern int pattern, int intensity, int... colors) {
    this.id = id;
    this.name = name;
    this.pattern = pattern;
    this.intensity = intensity;
    this.colors = colors;
  }

  public TdApi.BackgroundType type () {
    return new TdApi.BackgroundTypePattern(fill(colors), intensity, false, false);
  }

  private static TdApi.BackgroundFill fill (int... colors) {
    switch (colors.length) {
      case 1: return new TdApi.BackgroundFillSolid(colors[0]);
      case 2: return new TdApi.BackgroundFillGradient(colors[0], colors[1], 0);
      default: return new TdApi.BackgroundFillFreeformGradient(colors);
    }
  }

  private static final LocalWallpaper DEFAULT = new LocalWallpaper(TGBackground.ID_CATS_BLUE, "jx-cats-blue", CATS, 45, 0xdbe7f0, 0xb8d0e2);
  static final LocalWallpaper[] ALL = {
    DEFAULT,
    new LocalWallpaper(TGBackground.ID_CATS_BEIGE, "jx-leaves-beige", LEAVES, 45, 0xefe8d6, 0xdccfae),
    new LocalWallpaper(TGBackground.ID_CATS_GREEN, "jx-leaves-green", LEAVES, 45, 0xd9ebc9, 0xb2d398),
    new LocalWallpaper(TGBackground.ID_CATS_PINK, "jx-cats-pink", CATS, 45, 0xf8dfe9, 0xecbfd2),
    new LocalWallpaper(33, "jx-triangles-orange", TRIANGLES, 40, 0xfbe0c4, 0xeeb98a),
    new LocalWallpaper(114, "jx-bubbles-blue", BUBBLES, 45, 0xcfe6f7, 0x9cc6e6),
    new LocalWallpaper(5, "jx-hexagons-teal", HEXAGONS, 40, 0xcfe9e5, 0x9fcfd0),
    new LocalWallpaper(11, "jx-waves-sunset", WAVES, 40, 0xfbd3c9, 0xf2b8d0, 0xd7bff0, 0xfbe3b8),
    new LocalWallpaper(107, "jx-scales-lilac", SCALES, 40, 0xe4def5, 0xc4bbe8),
    new LocalWallpaper(112, "jx-dots-gray", DOTS, 40, 0xe9ebee, 0xcfd4da),
    new LocalWallpaper(10, "jx-stars-night", STARS, 55, 0x0d1526, 0x24304f),
    new LocalWallpaper(104, "jx-leaves-forest", LEAVES, 35, 0x101a17, 0x20332c),
    new LocalWallpaper(12, "jx-waves-deep", WAVES, 35, 0x0f1c24, 0x173a45, 0x1d2540),
    new LocalWallpaper(7, "jx-bubbles-black", BUBBLES, 30, 0x101114, 0x1b1d22),
  };

  /** Plain gradients, from light to dark. */
  static final TdApi.BackgroundFill[] GRADIENTS = {
    fill(0xe3f0ff, 0xf6e3f4),
    fill(0xffecd2, 0xfcb69f),
    fill(0xa1c4fd, 0xc2e9fb),
    fill(0xd4fc79, 0x96e6a1),
    fill(0x89c4c1, 0xb7d7a8, 0xf4e3b2, 0x9fb8d9),
    fill(0x2c3e50, 0x4b6b7b),
    fill(0x141e30, 0x243b55),
    fill(0x232526, 0x3a3d40),
  };

  /** Unknown wallpapers of Telegram become the default one. */
  public static @Nullable LocalWallpaper forId (int id) {
    if (id == 0 || id == TGBackground.ID_SOLID_BLUE)
      return null;
    for (LocalWallpaper wallpaper : ALL) {
      if (wallpaper.id == id)
        return wallpaper;
    }
    return DEFAULT;
  }

  public static @Nullable LocalWallpaper forName (@Nullable String name) {
    for (LocalWallpaper wallpaper : ALL) {
      if (wallpaper.name.equals(name))
        return wallpaper;
    }
    return null;
  }

  /** Never fails: a name that means nothing here gives the default wallpaper. */
  static LocalWallpaper forAnyName (@Nullable String name) {
    LocalWallpaper wallpaper = forName(name);
    return wallpaper != null ? wallpaper : DEFAULT;
  }

  private static final java.util.regex.Pattern FILL = java.util.regex.Pattern.compile("[0-9a-fA-F]{6}(?:-[0-9a-fA-F]{6}|(?:~[0-9a-fA-F]{6}){2,3})?");

  /** Colors written as in links and theme files: "rrggbb", "rrggbb-rrggbb?rotation=45", "rrggbb~rrggbb~rrggbb". */
  static @Nullable TdApi.BackgroundFill parseFill (@Nullable String name) {
    if (StringUtils.isEmpty(name))
      return null;
    int query = name.indexOf('?');
    String data = query == -1 ? name : name.substring(0, query);
    if (!FILL.matcher(data).matches())
      return null;
    String[] parts = data.split("[-~]");
    int[] colors = new int[parts.length];
    for (int i = 0; i < parts.length; i++) {
      colors[i] = Integer.parseInt(parts[i], 16);
    }
    TdApi.BackgroundFill fill = fill(colors);
    if (query != -1 && fill instanceof TdApi.BackgroundFillGradient) {
      for (String argument : name.substring(query + 1).split("&")) {
        if (argument.startsWith("rotation=")) {
          int angle = StringUtils.parseInt(argument.substring("rotation=".length()));
          ((TdApi.BackgroundFillGradient) fill).rotationAngle = Math.floorMod(angle, 360) / 45 * 45;
        }
      }
    }
    return fill;
  }

  // Drawing. Every tile is 240 units wide and continues seamlessly in all directions.

  private static final float TILE = 240f;

  public static Bitmap drawTile (@Pattern int pattern, int size) {
    Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
    Canvas c = new Canvas(bitmap);
    c.scale(size / TILE, size / TILE);
    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    paint.setColor(Color.BLACK);
    paint.setStyle(Paint.Style.STROKE);
    paint.setStrokeWidth(1.8f);
    paint.setStrokeCap(Paint.Cap.ROUND);
    paint.setStrokeJoin(Paint.Join.ROUND);
    switch (pattern) {
      case CATS: scatter(c, paint, new Path[] {cat(), paw(), fish(), cat(), paw()}); break;
      case BUBBLES: scatter(c, paint, new Path[] {bubble(), ring(), bubble(), lock(), ring()}); break;
      case LEAVES: scatter(c, paint, new Path[] {leaf(), flower(), leaf(), leaf(), flower()}); break;
      case STARS: scatter(c, paint, new Path[] {star(), dot(), moon(), dot(), star()}); break;
      case WAVES: waves(c, paint); break;
      case HEXAGONS: hexagons(c, paint); break;
      case TRIANGLES: triangles(c, paint); break;
      case SCALES: scales(c, paint); break;
      case DOTS: dots(c, paint); break;
    }
    return bitmap;
  }

  /** x, y, rotation, scale: places picked by hand so that figures don't touch each other. */
  private static final float[][] PLACES = {
    {30, 34, -14, 1f}, {92, 22, 18, .8f}, {152, 40, 8, .95f}, {208, 22, -20, .85f},
    {62, 88, 24, .85f}, {122, 94, -10, 1.05f}, {186, 90, 26, .8f}, {234, 82, -8, .9f},
    {24, 142, 12, .95f}, {86, 150, -24, .85f}, {150, 152, 16, .9f}, {206, 144, -12, 1.05f},
    {52, 204, -18, .9f}, {112, 208, 10, .8f}, {172, 208, -28, 1f}, {228, 204, 20, .8f},
  };

  private static void scatter (Canvas c, Paint paint, Path[] figures) {
    for (int i = 0; i < PLACES.length; i++) {
      float[] place = PLACES[i];
      for (int dx = -1; dx <= 1; dx++) {
        for (int dy = -1; dy <= 1; dy++) {
          c.save();
          c.translate(place[0] + dx * TILE, place[1] + dy * TILE);
          c.rotate(place[2]);
          c.scale(place[3], place[3]);
          c.drawPath(figures[i % figures.length], paint);
          c.restore();
        }
      }
    }
  }

  private static Path cat () {
    Path p = new Path();
    p.moveTo(-15, 2);
    p.lineTo(-15, -17);
    p.lineTo(-6, -10);
    p.quadTo(0, -12, 6, -10);
    p.lineTo(15, -17);
    p.lineTo(15, 2);
    p.cubicTo(15, 18, -15, 18, -15, 2);
    p.close();
    p.addCircle(-6, -1, 1.4f, Path.Direction.CW);
    p.addCircle(6, -1, 1.4f, Path.Direction.CW);
    p.moveTo(-4, 6);
    p.quadTo(-2, 9, 0, 6);
    p.quadTo(2, 9, 4, 6);
    p.moveTo(-10, 4); p.lineTo(-20, 2);
    p.moveTo(-10, 7); p.lineTo(-19, 9);
    p.moveTo(10, 4); p.lineTo(20, 2);
    p.moveTo(10, 7); p.lineTo(19, 9);
    return p;
  }

  private static Path paw () {
    Path p = new Path();
    p.moveTo(0, -1);
    p.cubicTo(8, -1, 13, 13, 5, 12);
    p.quadTo(0, 10, -5, 12);
    p.cubicTo(-13, 13, -8, -1, 0, -1);
    p.close();
    p.addCircle(-10, -4, 3, Path.Direction.CW);
    p.addCircle(-4, -9, 3.2f, Path.Direction.CW);
    p.addCircle(4, -9, 3.2f, Path.Direction.CW);
    p.addCircle(10, -4, 3, Path.Direction.CW);
    return p;
  }

  private static Path fish () {
    Path p = new Path();
    p.moveTo(-15, 0);
    p.quadTo(-3, -13, 9, 0);
    p.lineTo(17, -7);
    p.lineTo(17, 7);
    p.lineTo(9, 0);
    p.quadTo(-3, 13, -15, 0);
    p.addCircle(-8, -1, 1.2f, Path.Direction.CW);
    p.moveTo(-3, -4);
    p.quadTo(0, 0, -3, 4);
    return p;
  }

  private static Path bubble () {
    Path p = new Path();
    p.moveTo(-10, -13);
    p.lineTo(10, -13);
    p.quadTo(18, -13, 18, -5);
    p.lineTo(18, 2);
    p.quadTo(18, 10, 10, 10);
    p.lineTo(-6, 10);
    p.lineTo(-16, 16);
    p.lineTo(-14, 8);
    p.quadTo(-18, 6, -18, 2);
    p.lineTo(-18, -5);
    p.quadTo(-18, -13, -10, -13);
    p.close();
    p.moveTo(-9, -5); p.lineTo(9, -5);
    p.moveTo(-9, 2); p.lineTo(3, 2);
    return p;
  }

  private static Path ring () {
    Path p = new Path();
    p.addCircle(0, 0, 9, Path.Direction.CW);
    p.addCircle(12, -11, 3, Path.Direction.CW);
    return p;
  }

  private static Path lock () {
    Path p = new Path();
    p.addRoundRect(-10, -3, 10, 13, 3, 3, Path.Direction.CW);
    p.moveTo(-6, -3);
    p.lineTo(-6, -8);
    p.cubicTo(-6, -17, 6, -17, 6, -8);
    p.lineTo(6, -3);
    p.addCircle(0, 4, 1.8f, Path.Direction.CW);
    return p;
  }

  private static Path leaf () {
    Path p = new Path();
    p.moveTo(0, 18);
    p.lineTo(0, -8);
    p.moveTo(0, 13);
    p.cubicTo(-17, 6, -12, -10, 0, -19);
    p.cubicTo(12, -10, 17, 6, 0, 13);
    p.moveTo(0, 5); p.lineTo(-6, 0);
    p.moveTo(0, 5); p.lineTo(6, 0);
    p.moveTo(0, -2); p.lineTo(-5, -7);
    p.moveTo(0, -2); p.lineTo(5, -7);
    return p;
  }

  private static Path flower () {
    Path p = new Path();
    for (int i = 0; i < 5; i++) {
      double angle = Math.PI * 2 / 5 * i;
      p.addCircle((float) Math.cos(angle) * 7.5f, (float) Math.sin(angle) * 7.5f, 4.4f, Path.Direction.CW);
    }
    p.addCircle(0, 0, 2.6f, Path.Direction.CW);
    return p;
  }

  private static Path star () {
    Path p = new Path();
    p.moveTo(0, -14);
    p.quadTo(1.5f, -1.5f, 11, 0);
    p.quadTo(1.5f, 1.5f, 0, 14);
    p.quadTo(-1.5f, 1.5f, -11, 0);
    p.quadTo(-1.5f, -1.5f, 0, -14);
    p.close();
    return p;
  }

  private static Path moon () {
    Path p = new Path();
    p.moveTo(4, -12);
    p.cubicTo(-16, -12, -16, 12, 4, 12);
    p.cubicTo(-6, 6, -6, -6, 4, -12);
    p.close();
    return p;
  }

  private static Path dot () {
    Path p = new Path();
    p.addCircle(0, 0, 1.6f, Path.Direction.CW);
    p.addCircle(14, 9, 1f, Path.Direction.CW);
    p.addCircle(-12, 12, 1f, Path.Direction.CW);
    return p;
  }

  private static void waves (Canvas c, Paint paint) {
    for (int row = -1; row <= 12; row++) {
      Path p = new Path();
      for (int x = -4; x <= TILE + 4; x += 4) {
        double phase = Math.PI * 2 * x / TILE;
        // Each row repeats after 240 units, whatever its shift is
        float y = row * 20 + (float) (Math.sin(phase * 2 + (row & 3) * Math.PI / 2) * 5 + Math.sin(phase) * 4);
        if (x == -4) p.moveTo(x, y); else p.lineTo(x, y);
      }
      c.drawPath(p, paint);
    }
  }

  private static void hexagons (Canvas c, Paint paint) {
    // 6 columns and 4 pairs of rows: slightly stretched to fit the tile exactly
    final float w = TILE / 6f, h = TILE / 8f;
    for (int row = -1; row <= 8; row++) {
      for (int column = -1; column <= 6; column++) {
        float x = column * w + ((row & 1) != 0 ? w / 2f : 0), y = row * h;
        Path p = new Path();
        p.moveTo(x, y + h / 3f);
        p.lineTo(x + w / 2f, y);
        p.lineTo(x + w, y + h / 3f);
        p.lineTo(x + w, y + h);
        c.drawPath(p, paint);
      }
    }
  }

  private static void triangles (Canvas c, Paint paint) {
    final float w = TILE / 5f, h = TILE / 6f;
    for (int row = -1; row <= 6; row++) {
      for (int column = -1; column <= 5; column++) {
        float x = column * w + ((row & 1) != 0 ? w / 2f : 0), y = row * h;
        Path p = new Path();
        p.moveTo(x + w / 2f, y);
        p.lineTo(x, y + h);
        p.lineTo(x + w, y + h);
        p.close();
        c.drawPath(p, paint);
        if (Math.floorMod(column * 2 + row, 5) == 0) {
          paint.setAlpha(70);
          paint.setStyle(Paint.Style.FILL);
          c.drawPath(p, paint);
          paint.setStyle(Paint.Style.STROKE);
          paint.setAlpha(255);
        }
      }
    }
  }

  private static void scales (Canvas c, Paint paint) {
    final float step = TILE / 5f, r = step / 2f;
    for (int row = -1; row <= 11; row++) {
      for (int column = -1; column <= 5; column++) {
        float x = column * step + ((row & 1) != 0 ? r : 0), y = row * TILE / 10f;
        for (float radius : new float[] {r, r * .66f, r * .33f}) {
          c.drawArc(x - radius, y - radius, x + radius, y + radius, 180, 180, false, paint);
        }
      }
    }
  }

  private static void dots (Canvas c, Paint paint) {
    paint.setStyle(Paint.Style.FILL);
    for (int row = 0; row <= 12; row++) {
      for (int column = 0; column <= 12; column++) {
        if (((row + column) & 1) == 0) {
          c.drawCircle(column * 20, row * 20, (row % 4 == 0 && column % 4 == 0) ? 4f : 2.2f, paint);
        }
      }
    }
  }
}
