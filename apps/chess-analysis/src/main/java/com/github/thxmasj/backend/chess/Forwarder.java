package com.github.thxmasj.backend.chess;

import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpClient;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;
import reactor.core.publisher.Mono;

/// The HTTP client of the outboxes, the client of the JDK with a timeout as long as an analysis or a summary may
/// take, which the `JdkHttpClient` of the library doesn't have, and the headers of the credentials of the language
/// model, which are added as the requests are sent, so that they are not stored with them.
final class Forwarder implements HttpClient {

  private static final Duration connectTimeout = Duration.ofSeconds(10);
  /// The headers the JDK sets itself
  private static final Set<String> restrictedHeaders = Set.of("connection", "content-length", "expect", "host", "upgrade");

  private final java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder().connectTimeout(connectTimeout).build();
  private final Duration timeout;
  private final Headers credentials;

  Forwarder(Duration timeout, Headers credentials) {
    this.timeout = timeout;
    this.credentials = credentials;
  }

  @Override
  public Set<String> fixedHeaders() {
    return credentials.names();
  }

  @Override
  public Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message) {
    var request = java.net.http.HttpRequest.newBuilder(message.uri()).timeout(timeout);
    message.headers().forEach((name, value) -> {
      if (!restrictedHeaders.contains(name.toLowerCase()))
        request.header(name, value);
    });
    credentials.forEach(request::header);
    byte[] body = message.body();
    request.method(message.method().name(), body != null ? BodyPublishers.ofByteArray(body) : BodyPublishers.noBody());
    return Mono.fromFuture(() -> client.sendAsync(request.build(), BodyHandlers.ofByteArray()))
        .map(response -> {
          var headers = Headers.builder();
          response.headers().map().forEach((name, values) -> {
            if (!name.startsWith(":"))
              values.forEach(value -> headers.add(name, value.replaceAll("[\r\n\0]", " ")));
          });
          byte[] responseBody = response.body();
          return new HttpResponse<>(response.statusCode(), "", headers.build(), responseBody != null && responseBody.length > 0 ? responseBody : null);
        })
        .onErrorMap(CompletionException.class, e -> e.getCause() != null ? e.getCause() : e)
        .onErrorMap(HttpConnectTimeoutException.class, e -> (ConnectException) new ConnectException(e.getMessage()).initCause(e));
  }

  @Override
  public String toString() {
    return "Forwarder with the headers " + fixedHeaders().stream().sorted().collect(Collectors.joining(", "));
  }

}
