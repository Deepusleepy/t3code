package dev.deepu.fast.app.cloud

import dev.deepu.fast.core.EnvironmentId
import dev.deepu.fast.core.cloud.CLERK_ORIGIN
import dev.deepu.fast.core.cloud.CloudAccount
import dev.deepu.fast.core.cloud.CloudHttp
import dev.deepu.fast.core.cloud.RELAY_ORIGIN
import dev.deepu.fast.core.net.HttpRequest
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal class ConnectDisplayHttp(private val transport: CloudHttp) : CloudHttp {
  @Volatile private var emails = emptyMap<CloudAccount, String>()
  @Volatile var published = emptyMap<EnvironmentId, String>()
    private set

  fun email(account: CloudAccount) = emails[account]

  fun clear() {
    emails = emptyMap()
    published = emptyMap()
  }

  override suspend fun execute(request: HttpRequest) = transport.execute(request).also { reply ->
    val response = reply.response
    if (response.code !in 200..299) return@also
    val path = request.url.substringBefore('?')
    if (path == "$RELAY_ORIGIN/v1/environments") {
      published = buildMap {
        response.body.json()?.optJSONArray("environments")?.objects { environment ->
          if (environment.optJSONObject("endpoint")?.optString("providerKind") == "manual") {
            put(EnvironmentId(environment.optString("environmentId")), environment.optString("label"))
          }
        }
      }
    } else if (path == "$CLERK_ORIGIN/v1/client" || path.startsWith("$CLERK_ORIGIN/v1/client/sign_ins")) {
      val root = response.body.json()
      val payload = root?.optJSONObject("response")
      val client = root?.optJSONObject("client") ?: payload?.optJSONObject("client") ?: payload ?: root
      val sessions = client?.optJSONArray("sessions") ?: return@also
      emails = buildMap {
        sessions.objects { session ->
          if (session.optString("status") != "active") return@objects
          val user = session.optJSONObject("user") ?: return@objects
          val primary = user.optString("primary_email_address_id")
          user.optJSONArray("email_addresses")?.objects { address ->
            if (primary.isNotBlank() && address.optString("id") == primary) {
              put(CloudAccount(user.optString("id"), session.optString("id")), address.optString("email_address"))
            }
          }
        }
      }
    }
  }
}

private fun String.json() = try {
  JSONObject(this)
} catch (_: JSONException) {
  null
}

private inline fun JSONArray.objects(read: (JSONObject) -> Unit) {
  for (index in 0 until length()) optJSONObject(index)?.let(read)
}
