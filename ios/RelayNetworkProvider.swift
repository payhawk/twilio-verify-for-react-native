import Foundation
import TwilioVerifySDK

private let authPayloadKey = "AuthPayload"
private let challengesSegment = "Challenges"
// URLRequest has one idle timeout for connect and read. Above the backend's ~30 s Twilio call,
// so a slow Twilio answer arrives as a status, not a timeout.
private let relayTimeout: TimeInterval = 35

/// Where one challenge update goes instead of Twilio. Held in memory for that call only.
/// A class so `unregister` can tell this call's entry from a later call's for the same challenge.
final class RelayTarget {
    let url: URL
    let headers: [String: String]
    let factorSid: String

    init(url: URL, headers: [String: String], factorSid: String) {
        self.url = url
        self.headers = headers
        self.factorSid = factorSid
    }

    /// Reads the relay fields of an updateChallenge payload. Returns nil when it has no relayUrl.
    /// Throws when relayHeaders is not a map of strings or relayUrl is not https.
    static func from(payload: [String: Any], factorSid: String) throws -> RelayTarget? {
        // Sending without the caller's headers (its auth token) would get a 401 and log the user out.
        let headers: [String: String]
        switch payload["relayHeaders"] {
        case nil, is NSNull:
            headers = [:]
        case let value as [String: String]:
            headers = value
        default:
            throw RelayPayloadError(message: "relayHeaders values must be strings")
        }
        guard let relayUrl = payload["relayUrl"], !(relayUrl is NSNull) else {
            return nil
        }
        // The relay carries the caller's auth token, so it never goes over plain HTTP.
        guard let urlString = relayUrl as? String,
              let url = URL(string: urlString),
              url.scheme?.lowercased() == "https" else {
            throw RelayPayloadError(message: "relayUrl must be an https URL")
        }
        return RelayTarget(url: url, headers: headers, factorSid: factorSid)
    }
}

struct RelayPayloadError: Error {
    let message: String
}

/// Sends the SDK's challenge-update POST to the app's backend instead of Twilio, when the caller
/// registered a relay for that challenge. Every other request goes to Twilio unchanged.
final class RelayNetworkProvider: NetworkProvider {
    private let session = URLSession.shared
    // A redirect would carry the caller's headers to a URL it never chose.
    private let relaySession = URLSession(configuration: .default, delegate: RedirectRefuser(), delegateQueue: nil)
    private let lock = NSLock()
    private var targets: [String: RelayTarget] = [:]
    // Challenges that were ever relayed: their update must never reach Twilio, even when an
    // overlapping call (double tap) removed the entry first. Kept for the process lifetime.
    private var relayRequired: Set<String> = []

    func register(challengeSid: String, target: RelayTarget) {
        lock.lock()
        defer { lock.unlock() }
        relayRequired.insert(challengeSid)
        targets[challengeSid] = target
    }

    // Removes only this call's entry: a second tap on the same challenge may have replaced it, and
    // dropping that one would send the second call's POST to Twilio.
    func unregister(challengeSid: String, target: RelayTarget) {
        lock.lock()
        defer { lock.unlock() }
        if targets[challengeSid] === target {
            targets.removeValue(forKey: challengeSid)
        }
    }

    func execute(_ urlRequest: URLRequest, success: @escaping SuccessResponseBlock, failure: @escaping FailureBlock) {
        switch route(for: urlRequest) {
        case .relay(let target, let authPayload):
            relay(target: target, authPayload: authPayload, success: success, failure: failure)
        case .refuse:
            failure(URLError(.cancelled))
        case .passThrough:
            passThrough(urlRequest, success: success, failure: failure)
        }
    }

    private enum Route {
        case relay(RelayTarget, String)
        case refuse
        case passThrough
    }

    private func route(for urlRequest: URLRequest) -> Route {
        guard urlRequest.httpMethod == "POST",
              let url = urlRequest.url,
              url.pathComponents.count >= 2,
              url.pathComponents[url.pathComponents.count - 2] == challengesSegment else {
            return .passThrough
        }
        let challengeSid = url.lastPathComponent
        lock.lock()
        let target = targets[challengeSid]
        let relayed = target != nil || relayRequired.contains(challengeSid)
        lock.unlock()
        guard relayed else {
            return .passThrough
        }
        // A relayed challenge's POST never reaches Twilio: no entry left, or an SDK body we don't know.
        guard let target = target,
              let body = urlRequest.httpBody,
              let authPayload = formValue(authPayloadKey, in: body) else {
            return .refuse
        }
        return .relay(target, authPayload)
    }

    // The SDK sends the update as a percent-encoded form body.
    private func formValue(_ name: String, in body: Data) -> String? {
        guard let form = String(data: body, encoding: .utf8) else {
            return nil
        }
        for pair in form.split(separator: "&") {
            let parts = pair.split(separator: "=", maxSplits: 1)
            if parts.count == 2, parts[0] == name {
                return String(parts[1]).removingPercentEncoding
            }
        }
        return nil
    }

    private func relay(target: RelayTarget, authPayload: String, success: @escaping SuccessResponseBlock, failure: @escaping FailureBlock) {
        var request = URLRequest(url: target.url, timeoutInterval: relayTimeout)
        request.httpMethod = "POST"
        target.headers.forEach { request.setValue($0.value, forHTTPHeaderField: $0.key) }
        // Set last so a caller header can't replace it.
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        do {
            request.httpBody = try JSONSerialization.data(withJSONObject: ["deviceId": target.factorSid, "proof": authPayload])
        } catch {
            failure(NetworkError.invalidBody)
            return
        }
        relaySession.dataTask(with: request) { data, response, error in
            if let error = error {
                failure(error)
                return
            }
            guard let response = response as? HTTPURLResponse else {
                failure(NetworkError.invalidResponse(errorResponse: data ?? Data()))
                return
            }
            guard response.statusCode < 300 else {
                // No headers: a 401 with a Date header makes the SDK sync its clock and POST again.
                failure(NetworkError.failureStatusCode(failureResponse: FailureResponse(statusCode: response.statusCode, errorData: data ?? Data(), headers: [:])))
                return
            }
            // The SDK ignores the body and confirms the update by re-fetching the challenge.
            success(NetworkResponse(data: Data(), headers: [:]))
        }.resume()
    }

    // Same behaviour as the SDK's internal NetworkAdapter, which is not public.
    private func passThrough(_ urlRequest: URLRequest, success: @escaping SuccessResponseBlock, failure: @escaping FailureBlock) {
        session.dataTask(with: urlRequest) { data, response, error in
            if let error = error {
                failure(error)
                return
            }
            guard let data = data else {
                failure(NetworkError.invalidData)
                return
            }
            guard let response = response as? HTTPURLResponse else {
                failure(NetworkError.invalidResponse(errorResponse: data))
                return
            }
            guard response.statusCode < 300 else {
                failure(NetworkError.failureStatusCode(failureResponse: FailureResponse(statusCode: response.statusCode, errorData: data, headers: response.allHeaderFields)))
                return
            }
            success(NetworkResponse(data: data, headers: response.allHeaderFields))
        }.resume()
    }
}

/// Completes the task with the 3xx response itself, which the relay reports as a failure.
private final class RedirectRefuser: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
