package com.twilio.verify.reactnative

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

private const val FACTOR_SID = "YF0"

class RelayTargetTest {
  @Test
  fun `returns no target without relayUrl`() {
    assertNull(RelayTarget.from(mapOf("relayUrl" to null), FACTOR_SID))
    assertNull(RelayTarget.from(emptyMap(), FACTOR_SID))
  }

  @Test
  fun `reads url, headers and factor sid`() {
    val target = RelayTarget.from(
      mapOf("relayUrl" to "https://api.example.com/resolve", "relayHeaders" to mapOf("Authorization" to "Bearer t")),
      FACTOR_SID
    )!!

    assertEquals("https://api.example.com/resolve", target.url.toString())
    assertEquals(mapOf("Authorization" to "Bearer t"), target.headers)
    assertEquals(FACTOR_SID, target.factorSid)
  }

  @Test
  fun `treats null relayHeaders as no headers`() {
    val target = RelayTarget.from(mapOf("relayUrl" to "https://api.example.com/resolve", "relayHeaders" to null), FACTOR_SID)!!

    assertEquals(emptyMap<String, String>(), target.headers)
  }

  @Test
  fun `rejects a relayUrl that is not https`() {
    listOf("http://api.example.com/resolve", "not a url", 42.0).forEach { relayUrl ->
      val error = assertThrows(IllegalArgumentException::class.java) {
        RelayTarget.from(mapOf("relayUrl" to relayUrl), FACTOR_SID)
      }
      assertEquals("relayUrl must be an https URL", error.message)
    }
  }

  @Test
  fun `rejects relayHeaders that are not a map of strings`() {
    listOf(mapOf("Authorization" to 1.0), "Bearer t").forEach { headers ->
      val error = assertThrows(IllegalArgumentException::class.java) {
        RelayTarget.from(mapOf("relayUrl" to "https://api.example.com/resolve", "relayHeaders" to headers), FACTOR_SID)
      }
      assertEquals("relayHeaders values must be strings", error.message)
    }
  }
}
