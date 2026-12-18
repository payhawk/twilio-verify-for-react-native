package com.twilio.verify.reactnative

import com.twilio.verify.networking.HttpMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

private const val CHALLENGE_SID = "YC00000000000000000000000000000001"
private const val CHALLENGE_URL =
  "https://verify.twilio.com/v2/Services/VA0/Entities/e1/Factors/YF0/Challenges/$CHALLENGE_SID"

class RelayNetworkProviderTest {
  private val provider = RelayNetworkProvider()
  private val target = RelayTarget(URL("https://api.example.com/resolve"), mapOf("Authorization" to "Bearer t"), "YF0")

  private fun request(
    method: HttpMethod = HttpMethod.Post,
    url: String = CHALLENGE_URL,
    body: Map<String, Any>? = mapOf("Status" to "approved", "AuthPayload" to "signed-jwt")
  ) = TestRequests.create(method, URL(url), body)

  @Test
  fun `passes through requests for challenges that were never relayed`() {
    assertSame(RelayNetworkProvider.Route.PassThrough, provider.route(request()))
  }

  @Test
  fun `passes through non-update requests for a relayed challenge`() {
    provider.register(CHALLENGE_SID, target)

    assertSame(RelayNetworkProvider.Route.PassThrough, provider.route(request(method = HttpMethod.Get)))
    assertSame(
      RelayNetworkProvider.Route.PassThrough,
      provider.route(request(url = "https://verify.twilio.com/v2/Services/VA0/Entities/e1/Factors/YF0"))
    )
  }

  @Test
  fun `relays the update POST of a registered challenge`() {
    provider.register(CHALLENGE_SID, target)

    val route = provider.route(request())

    assertTrue(route is RelayNetworkProvider.Route.Relay)
    route as RelayNetworkProvider.Route.Relay
    assertSame(target, route.target)
    assertEquals("signed-jwt", route.authPayload)
  }

  @Test
  fun `refuses a registered challenge update without AuthPayload`() {
    provider.register(CHALLENGE_SID, target)

    assertSame(RelayNetworkProvider.Route.Refuse, provider.route(request(body = mapOf("Status" to "approved"))))
  }

  @Test
  fun `refuses a double tap's earlier update after the later call removed the entry`() {
    val second = RelayTarget(target.url, target.headers, target.factorSid)
    provider.register(CHALLENGE_SID, target)
    provider.register(CHALLENGE_SID, second)
    provider.unregister(CHALLENGE_SID, second)

    assertSame(RelayNetworkProvider.Route.Refuse, provider.route(request()))
  }

  @Test
  fun `keeps the later call's entry when the earlier call finishes first`() {
    val second = RelayTarget(target.url, target.headers, target.factorSid)
    provider.register(CHALLENGE_SID, target)
    provider.register(CHALLENGE_SID, second)
    provider.unregister(CHALLENGE_SID, target)

    val route = provider.route(request())

    assertTrue(route is RelayNetworkProvider.Route.Relay)
    assertSame(second, (route as RelayNetworkProvider.Route.Relay).target)
  }

  @Test
  fun `refuses a non-relay update for a previously relayed challenge`() {
    provider.register(CHALLENGE_SID, target)
    provider.unregister(CHALLENGE_SID, target)

    assertSame(RelayNetworkProvider.Route.Refuse, provider.route(request()))
  }
}
