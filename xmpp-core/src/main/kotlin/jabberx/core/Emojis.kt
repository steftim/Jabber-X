package jabberx.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import java.io.File

/** Зображення реакцій. Telegram завантажує їх зі свого сервера, а тут їх малює системний шрифт. */
internal object Emojis {
  const val SIZE = 192
  const val DEFAULT = "👍"

  private val ALL = ("👍 👎 ❤️ 🔥 🥰 👏 😁 🤔 🤯 😱 🤬 😢 🎉 🤩 🤮 💩 🙏 👌 🕊 🤡 🥱 🥴 😍 🐳 ❤️‍🔥 🌚 🌭 💯 🤣 ⚡️ 🍌 🏆 💔 🤨 😐 🍓 🍾 💋 🖕 😈 " +
    "😴 😭 🤓 👻 👨‍💻 👀 🎃 🙈 😇 😨 🤝 ✍️ 🤗 🫡 🎅 🎄 ☃️ 💅 🤪 🗿 🆒 💘 🙉 🦄 😘 💊 🙊 😎 👾 🤷 😡 😂 ✅ ❌ ❗️ ❓").split(' ')

  /** Лише ті, які вміє намалювати цей пристрій. */
  val active: List<String> by lazy { Paint().let { p -> ALL.filter(p::hasGlyph) }.ifEmpty { ALL } }

  fun draw(emoji: String, file: File) {
    val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    paint.textSize = SIZE * 0.68f
    val width = paint.measureText(emoji)
    if (width > SIZE * 0.85f) paint.textSize *= SIZE * 0.85f / width
    val metrics = paint.fontMetrics
    paint.textAlign = Paint.Align.CENTER
    Canvas(bitmap).drawText(emoji, SIZE / 2f, (SIZE - metrics.ascent - metrics.descent) / 2f, paint)
    val part = File(file.path + ".part")
    file.parentFile!!.mkdirs()
    part.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bitmap.recycle()
    if (!part.renameTo(file)) throw java.io.IOException("rename")
  }
}
