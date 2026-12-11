package com.github.thxmasj.backend.http.outbox;

import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import reactor.core.publisher.Mono;

/// An HTTP client of the JDK, e.g. for the token requests an at-most-once outbox sends to an OpenID Connect provider,
/// which the backoffice and the identity provider send with it as they call the provider with the HTTP client of the
/// JDK otherwise. The [NettyHttpClient] can't be built into a native image with its TLS context, which holds a
/// `SecureRandom` created when the image is built.
///
/// A connection which can't be made is told the outbox as a [ConnectException], as the outbox treats it as a request
/// never sent (see [ExchangeFailures]). A response which doesn't come in time is told as a [TimeoutException], and a
/// connection which broke after it was made as a [ConnectionDroppedException], as [NettyHttpClient] does. So is a
/// failed TLS handshake, unlike with [NettyHttpClient], as this client doesn't tell whether the request was started
/// before it, e.g. by a renegotiation.
public final class JdkHttpClient implements HttpClient {

  private static final Duration timeout = Duration.ofSeconds(10);
  /// The headers the HTTP client of the JDK sets itself, from the URI and the body of the request, which are left out of
  /// the message rather than refused, as e.g. a request forwarded from an inbox has them. The client has no
  /// [#fixedHeaders()] of its own.
  private static final Set<String> restrictedHeaders = Set.of("connection", "content-length", "expect", "host", "upgrade");

  private final java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder().connectTimeout(timeout).build();

  @Override
  public Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message, Duration maxWait) {
    var request = java.net.http.HttpRequest.newBuilder(message.uri()).timeout(timeout);
    message.headers().forEach((name, value) -> {
      if (!restrictedHeaders.contains(name.toLowerCase()))
        request.header(name, value);
    });
    byte[] body = message.body();
    request.method(message.method().name(), body != null ? BodyPublishers.ofByteArray(body) : BodyPublishers.noBody());
    // The time a timeout tells is measured from when the request is sent, as the Netty client does, or from now if the
    // timeout comes before it was
    var sent = new AtomicLong(System.nanoTime());
    return Mono.fromFuture(() -> {
          sent.set(System.nanoTime());
          return client.sendAsync(request.build(), BodyHandlers.ofByteArray());
        })
        .map(response -> {
          byte[] responseBody = response.body();
          return new HttpResponse<>(response.statusCode(), "", headers(response.headers()), responseBody != null && responseBody.length > 0 ? responseBody : null);
        })
        .onErrorMap(CompletionException.class, e -> e.getCause() != null ? e.getCause() : e)
        .onErrorMap(HttpConnectTimeoutException.class, e -> (ConnectException) new ConnectException(e.getMessage()).initCause(e))
        // After the connect timeout, which is a timeout too
        .onErrorMap(HttpTimeoutException.class, e -> new TimeoutException(Duration.ofNanos(System.nanoTime() - sent.get()), e))
        // The JDK's client doesn't tell whether it started writing the request, so a failed TLS handshake is taken to
        // be one after it was, e.g. of a renegotiation, which the request may have been handled before
        .onErrorMap(failure -> ExchangeFailures.classified(failure, _ -> false, true));
  }

  /// The headers of a response, with every value of a name, cleaned up as [Headers#ofResponseEntries(List)] does.
  /// Over HTTP/2 the client gives the pseudo-headers too, e.g. `:status`, which are not headers. The client gives the
  /// headers by name, sorted, so unlike those of the [NettyHttpClient] they are not in the order received, but the
  /// values of a name are.
  static Headers headers(java.net.http.HttpHeaders received) {
    var entries = new ArrayList<Map.Entry<String, String>>();
    received.map().forEach((name, values) -> {
      if (!name.startsWith(":"))
        values.forEach(value -> entries.add(Map.entry(name, value)));
    });
    return Headers.ofResponseEntries(entries);
  }

}
