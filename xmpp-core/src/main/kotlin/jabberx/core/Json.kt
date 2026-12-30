package jabberx.core

import org.drinkless.tdlib.TdApi
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal object Json {
  @Throws(JSONException::class)
  fun parse(json: String): TdApi.JsonValue {
    val tokener = JSONTokener(json)
    val result = wrap(tokener.nextValue())
    if (tokener.nextClean() != 0.toChar()) throw JSONException("Зайвий текст після JSON")
    return result
  }

  private fun wrap(value: Any?): TdApi.JsonValue = when (value) {
    null, JSONObject.NULL -> TdApi.JsonValueNull()
    is Boolean -> TdApi.JsonValueBoolean(value)
    is Number -> TdApi.JsonValueNumber(value.toDouble())
    is JSONArray -> TdApi.JsonValueArray(Array(value.length()) { wrap(value.get(it)) })
    is JSONObject -> TdApi.JsonValueObject(
      value.keys().asSequence().map { TdApi.JsonObjectMember(it, wrap(value.get(it))) }.toList().toTypedArray()
    )
    else -> TdApi.JsonValueString(value.toString())
  }

  fun stringify(value: TdApi.JsonValue): String = StringBuilder().also { write(it, value) }.toString()

  private fun write(out: StringBuilder, value: TdApi.JsonValue) {
    when (value) {
      is TdApi.JsonValueNull -> out.append("null")
      is TdApi.JsonValueBoolean -> out.append(value.value)
      is TdApi.JsonValueNumber -> {
        val number = value.value
        val integer = number.toLong()
        // 2^53: далі double вже не зберігає цілі числа точно
        if (integer.toDouble() == number && Math.abs(number) <= 9007199254740992.0) out.append(integer) else out.append(number)
      }
      is TdApi.JsonValueString -> out.append(JSONObject.quote(value.value))
      is TdApi.JsonValueArray -> {
        out.append('[')
        value.values.forEachIndexed { index, item ->
          if (index > 0) out.append(',')
          write(out, item)
        }
        out.append(']')
      }
      is TdApi.JsonValueObject -> {
        out.append('{')
        value.members.forEachIndexed { index, member ->
          if (index > 0) out.append(',')
          out.append(JSONObject.quote(member.key)).append(':')
          write(out, member.value)
        }
        out.append('}')
      }
    }
  }
}
