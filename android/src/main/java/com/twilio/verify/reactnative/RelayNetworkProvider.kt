package com.twilio.verify.reactnative

import com.twilio.verify.networking.FailureResponse
import com.twilio.verify.networking.HttpMethod
import com.twilio.verify.networking.NetworkAdapter
import com.twilio.verify.networking.NetworkException
import com.twilio.verify.networking.NetworkProvider
import com.twilio.verify.networking.Request
import com.twilio.verify.networking.Response
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

private const val AUTH_PAYLOAD_KEY = "AuthPayload"
private const val CHALLENGES_SEGMENT = "Challenges"
private const val RELAY_CONNECT_TIMEOUT_MS = 15_000
// Above the backend's ~30 s Twilio call, so a slow Twilio answer arrives as a status, not a timeout.
private const val RELAY_READ_TIMEOUT_MS = 35_000

/** Where one challenge update goes instead of Twilio. Held in memory for that call only. */
class RelayTarget(
  val url: String,
  val headers: Map<String, String>,
  val factorSid: String
)

/**
 * Sends the SDK's challenge-update POST to the app's backend instead of Twilio, when the caller
 * registered a relay for that challenge. Every other request goes to Twilio unchanged.
 */
class RelayNetworkProvider : NetworkProvider {
  private val delegate = NetworkAdapter()
  private val targets = ConcurrentHashMap<String, RelayTarget>()

  // Challenges that were ever relayed: their update must never reach Twilio, even when an
  // overlapping call (double tap) removed the entry first. Kept for the process lifetime.
  private val relayRequired = ConcurrentHashMap.newKeySet<String>()

  fun register(challengeSid: String, target: RelayTarget) {
    relayRequired.add(challengeSid)
    targets[challengeSid] = target
  }

  // Removes only this call's entry: a second tap on the same challenge may have replaced it, and
  // dropping that one would send the second call's POST to Twilio.
  fun unregister(challengeSid: String, target: RelayTarget) {
    targets.remove(challengeSid, target)
  }

  override fun execute(
    request: Request,
    success: (response: Response) -> Unit,
    error: (NetworkException) -> Unit
  ) {
    val authPayload = request.body?.get(AUTH_PAYLOAD_KEY) as? String
    val segments = request.url.path.trimEnd('/').split('/')
    val challengeSid = if (
      request.httpMethod == HttpMethod.Post &&
      segments.size >= 2 &&
      segments[segments.size - 2] == CHALLENGES_SEGMENT
    ) segments.last() else null

    val target = challengeSid?.let { targets[it] }
    when {
      challengeSid == null || (target == null && challengeSid !in relayRequired) ->
        delegate.execute(request, success, error)
      target != null && authPayload != null -> relay(target, authPayload, success, error)
      // A relayed challenge's POST never reaches Twilio: no entry left, or an SDK body we don't know.
      else -> error(NetworkException(IllegalStateException("Relay refused this challenge update")))
    }
  }

  private fun relay(
    target: RelayTarget,
    authPayload: String,
    success: (response: Response) -> Unit,
    error: (NetworkException) -> Unit
  ) {
    // Callbacks run after the connection is closed, so a throwing callback is not reported twice.
    val failure: NetworkException? = try {
      post(target, authPayload)
    } catch (e: Exception) {
      NetworkException(e)
    }
    if (failure == null) {
      // The SDK ignores the body and confirms the update by re-fetching the challenge.
      success(Response(body = "", headers = emptyMap()))
    } else {
      error(failure)
    }
  }

  /** Returns null on a 2xx answer, otherwise the failure to report to the SDK. */
  private fun post(target: RelayTarget, authPayload: String): NetworkException? {
    val url = URL(target.url)
    // The request carries a bearer token, so it never goes over plain HTTP.
    require(url.protocol == "https") { "Relay URL must use https" }
    val connection = url.openConnection() as HttpURLConnection
    try {
      connection.requestMethod = HttpMethod.Post.method
      connection.connectTimeout = RELAY_CONNECT_TIMEOUT_MS
      connection.readTimeout = RELAY_READ_TIMEOUT_MS
      // A redirect would carry the caller's headers to a URL it never chose.
      connection.instanceFollowRedirects = false
      connection.doOutput = true
      connection.setRequestProperty("Content-Type", "application/json")
      target.headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
      val body = JSONObject()
        .put("factorId", target.factorSid)
        .put("authPayload", authPayload)
        .toString()
      connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

      val statusCode = connection.responseCode
      if (statusCode < 300) {
        return null
      }
      val errorBody = connection.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
      // No headers: a 401 with a Date header makes the SDK sync its clock and POST again.
      return NetworkException(FailureResponse(statusCode, errorBody, emptyMap()))
    } finally {
      connection.disconnect()
    }
  }
}
