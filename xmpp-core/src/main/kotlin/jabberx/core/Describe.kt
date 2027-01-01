package jabberx.core

import org.drinkless.tdlib.TdApi
import java.lang.reflect.Modifier

/** Текстовий вигляд об'єктів TdApi для журналів. Секретні поля приховано. */
object Describe {
  private val SECRET = Regex("password|passphrase|secret|encryptionKey|apiHash|token|customParameters|current|new", RegexOption.IGNORE_CASE)
  private val PRIVATE_TEXT = Regex("^(text|caption|quote|draft|note)$", RegexOption.IGNORE_CASE)
  private const val MAX_DEPTH = 8

  @JvmStatic
  fun describe(value: TdApi.Object): String = StringBuilder().also { write(it, value, 0) }.toString()

  private fun write(out: StringBuilder, value: Any?, depth: Int) {
    when (value) {
      null -> out.append("null")
      is String -> out.append('"').append(value).append('"')
      is ByteArray -> out.append("bytes[").append(value.size).append(']')
      is IntArray -> out.append(value.contentToString())
      is LongArray -> out.append(value.contentToString())
      is DoubleArray -> out.append(value.contentToString())
      is Array<*> -> {
        out.append('[')
        value.forEachIndexed { index, item ->
          if (index > 0) out.append(", ")
          write(out, item, depth + 1)
        }
        out.append(']')
      }
      is TdApi.Object -> {
        out.append(value.javaClass.simpleName)
        if (depth >= MAX_DEPTH) {
          out.append("{…}")
          return
        }
        out.append('{')
        var first = true
        for (field in value.javaClass.fields) {
          if (Modifier.isStatic(field.modifiers)) continue
          if (!first) out.append(", ")
          first = false
          out.append(field.name).append('=')
          val content = field.get(value)
          if (content != null && !field.type.isPrimitive && content !is TdApi.Object && SECRET.containsMatchIn(field.name)) {
            out.append("***")
          } else if (content is String && PRIVATE_TEXT.matches(field.name)) {
            out.append("string[").append(content.length).append(']')
          } else {
            write(out, content, depth + 1)
          }
        }
        out.append('}')
      }
      else -> out.append(value)
    }
  }
}
