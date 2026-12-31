package dev.deepu.fast.core.cloud

import dev.deepu.fast.core.auth.PairingLinks
import dev.deepu.fast.core.net.HttpRequest
import dev.deepu.fast.core.net.HttpResponse
import dev.deepu.fast.core.wire.JsonReader
import dev.deepu.fast.core.wire.WireFault

const val CLERK_ORIGIN = "https://clerk.t3.codes"
const val RELAY_ORIGIN = "https://relay.t3.codes"
const val RELAY_TEMPLATE = "t3-relay"
const val RELAY_CLIENT_ID = "t3-mobile"

fun interface CloudHttp {
  suspend fun execute(request: HttpRequest): CloudResponse
}

class CloudResponse(
  val response: HttpResponse,
  val authorization: String? = null,
  val retryAfter: String? = null,
  private val interrupted: Boolean = false,
) {
  fun checked(): HttpResponse {
    if (response.code in 200..299) {
      if (interrupted) throw WireFault("Incomplete cloud response")
      return response
    }
    var code: String? = null
    var reason: String? = null
    try {
      val reader = JsonReader(response.body)
      reader.fields {
        when (it) {
          "code", "error" -> if (code == null && isString()) code = readString() else skipValue()
          "reason" -> if (isString()) reason = readString() else skipValue()
          "errors" -> if (isArray()) elements {
            if (isObject()) fields {
              if (it == "code" && code == null && isString()) code = readString() else skipValue()
            } else skipValue()
          } else skipValue()
          else -> skipValue()
        }
      }
      reader.expectEnd()
    } catch (_: WireFault) {
      code = null
      reason = null
    }
    throw CloudFailure(response.code, code, reason, retryAfter)
  }
}

class CloudFailure(
  val status: Int,
  val code: String? = null,
  val reason: String? = null,
  val retryAfter: String? = null,
) : Exception("Cloud request failed (HTTP $status)")

internal const val FORM = "application/x-www-form-urlencoded"

internal fun form(vararg values: Pair<String, String>) =
  values.joinToString("&") { (key, value) -> "$key=${PairingLinks.formEncode(value)}" }

internal fun segment(value: String): String {
  require(value.isNotBlank() && value != "." && value != "..")
  return PairingLinks.formEncode(value).replace("+", "%20")
}

internal inline fun JsonReader.fields(read: JsonReader.(String) -> Unit) {
  beginObject()
  while (true) read(nextKeyString() ?: break)
}

internal inline fun JsonReader.elements(read: JsonReader.() -> Unit) {
  beginArray()
  while (nextElement()) read()
}

internal fun String?.required() = takeUnless { it.isNullOrBlank() } ?: throw WireFault("Incomplete cloud response")
