package com.twilio.verify.reactnative;

import com.twilio.verify.networking.HttpMethod;
import com.twilio.verify.networking.Request;

import java.net.URL;
import java.util.Collections;
import java.util.Map;

/** Request's constructor is Kotlin-internal to the SDK; Java can still call it, Kotlin can't. */
final class TestRequests {
  private TestRequests() {}

  static Request create(HttpMethod method, URL url, Map<String, ?> body) {
    return new Request(method, url, body, Collections.emptyMap(), "");
  }
}
