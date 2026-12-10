package com.github.thxmasj.backend.http;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;

import com.github.thxmasj.backend.core.internal.Debug;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import java.net.URI;
import java.net.URLEncoder;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import reactor.core.publisher.Mono;

public class AccessTokenSupplier implements Supplier<String>, AutoCloseable {

  private final AtomicReference<AccessToken> cachedToken = new AtomicReference<>();
  // Daemon thread, so a pending (re)fetch never keeps the JVM alive, e.g. after a failed application startup
  private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
    var thread = new Thread(r, "access-token-supplier");
    thread.setDaemon(true);
    return thread;
  });
  private final Clock clock;
  /// Completed when the next token is fetched, and then replaced by a new one, so that a request without a token which
  /// can be used, as none is fetched yet or the one fetched last has expired, can wait for the next one
  private final AtomicReference<CompletableFuture<Void>> nextFetched = new AtomicReference<>(new CompletableFuture<>());

  private boolean shutDown;

  /// How long the client fetching a token may wait before it sends the request for it, e.g. for a token of its own
  private static final Duration FETCH_MAX_WAIT = Duration.ofSeconds(10);
  private final HttpClient httpClient;
  private final URI url;
  private final Headers headers;
  private final byte[] body;

  private AccessTokenSupplier(
      URI url,
      Map<String, String> headers,
      byte[] body,
      Clock clock,
      HttpClient httpClient
  ) {
    this.url = url;
    var fields = Headers.builder();
    headers.forEach(fields::add);
    this.headers = fields.build();
    this.body = body;
    this.clock = clock;
    this.httpClient = httpClient;
    scheduleFetch(Duration.ZERO);
  }


  private void scheduleFetch(Duration duration) {
    if (shutDown)
      return;
    scheduler.schedule(this::fetch, duration.toMillis(), TimeUnit.MILLISECONDS);
  }

  private void fetch() {
    httpClient.exchange(new HttpRequest<>(Method.POST, url, headers, body), FETCH_MAX_WAIT)
        .doOnNext(this::onNext)
        .doOnError(this::onError)
        .block();
  }

  private void onNext(HttpResponse<byte[]> item) {
    if (item.statusCode() < 200 || item.statusCode() > 299) {
      onError(new AccessFailed(String.format(
              "Could not get access token from %s. HTTP status: %s. HTTP payload: %s",
              url.toString(),
              item.statusCode(),
              new String(item.body())
          ))
      );
      return;
    }
    AccessToken token;
    try {
      token = AccessToken.parse(new String(item.body()), clock);
    } catch (Exception e) {
      onError(e);
      return;
    }
    cachedToken.set(token);
    // After the token is set, so that a waiter which read the future before finds either the token or its completion
    nextFetched.getAndSet(new CompletableFuture<>()).complete(null);
    scheduleFetch(Duration.between(clock.instant(), token.expiry().minusSeconds(10)));
  }

  /// The token fetched last, if it hasn't expired, or else the next one fetched, waited for without blocking for at
  /// most the time given, e.g. what is left of the timeout of a request, so that one which can't be sent for want of a
  /// token is told so in time. A token is waited for both before the first one is fetched and while one which has
  /// expired is fetched again.
  ///
  /// @param maxWait how long to wait for a token, if there is none which can be used
  /// @return the token, or an [AccessFailed] if none was fetched in time
  public Mono<String> token(Duration maxWait) {
    return Mono.defer(() -> {
      // Read before the token, so that a token fetched in between completes it
      CompletableFuture<Void> next = nextFetched.get();
      String token = usable();
      if (token != null)
        return Mono.just(token);
      if (!maxWait.isPositive())
        return Mono.fromCallable(this::current);
      // A future of its own, so that cancelling the wait doesn't cancel the fetch
      return Mono.fromFuture(next.thenApply(_ -> true))
          .timeout(
              maxWait,
              Mono.error(() -> new AccessFailed("No access token fetched from " + url + " within " + maxWait))
          )
          .then(Mono.fromCallable(this::current));
    });
  }

  /// The token fetched last, or null if none is fetched yet or it has expired
  private String usable() {
    AccessToken token = cachedToken.get();
    return token != null && clock.instant().isBefore(token.expiry()) ? token.token() : null;
  }

  /// The token fetched last, at once, without waiting for one to be fetched
  ///
  /// @throws AccessFailed if no token has been fetched yet, or the one fetched last has expired, as fetching a new one
  ///                      failed
  public String current() {
    AccessToken token = cachedToken.get();
    if (token == null)
      throw new AccessFailed("No access token fetched yet from " + url);
    if (!clock.instant().isBefore(token.expiry()))
      throw new AccessFailed("The access token from " + url + " expired at " + token.expiry());
    return token.token();
  }

  /// The token fetched last, if it hasn't expired, or else the next one fetched, waited for for up to 10 seconds
  ///
  /// @throws AccessFailed if no token was fetched in time
  @Override
  public String get() {
    CompletableFuture<Void> next = nextFetched.get();
    String token = usable();
    if (token != null)
      return token;
    long t0 = System.currentTimeMillis();
    try {
      next.get(10, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      throw new AccessFailed("No access token available from " + url);
    } catch (ExecutionException e) {
      // Unreachable, as the future is only ever completed normally, but Future.get declares it
      throw new IllegalStateException(e);
    } catch (InterruptedException e) {
      throw new AccessFailed(
          "Interrupted while waiting for access token after %d ms (from: %s)"
          .formatted(
              System.currentTimeMillis() - t0,
              Stream.of(e.getStackTrace()).map(StackTraceElement::toString).collect(joining("\n"))
          ),
          e
      );
    }
    return current();
  }

  private void onError(Throwable throwable) {
    Debug.log("AccessTokenSupplier.onError: URL " + url + ": " + throwable.getMessage());
    scheduleFetch(Duration.ofSeconds(5));
  }

  public synchronized void shutDown() {
    shutDown = true;
    // Drops the pending (re)fetch too, which would otherwise keep the thread until it has run
    scheduler.shutdownNow();
  }

  @Override
  public void close() {
    shutDown();
  }

  public static class Builder {

    private URI url;
    private HttpClient httpClient;
    private Clock clock = Clock.systemDefaultZone();
    private final Map<String, String> headers = new HashMap<>(Map.of(
        "Content-Type",
        "application/x-www-form-urlencoded"
    ));
    private String grantType;
    private final List<String> scopes = new ArrayList<>();

    public Builder(HttpClient httpClient, URI uri) {
      this.httpClient = httpClient;
      this.url = uri;
    }

    public Builder clientCredentials(String id, String secret) {
      headers.put(
          "Authorization",
          "Basic " + Base64.getEncoder().encodeToString((URLEncoder.encode(id, UTF_8) + ":" + URLEncoder.encode(secret, UTF_8)).getBytes(UTF_8))
      );
      return grantType("client_credentials");
    }

    private Builder grantType(String grantType) {
      this.grantType = grantType;
      return this;
    }

    public Builder scopes(List<String> scopes) {
      this.scopes.addAll(scopes);
      return this;
    }

    public Builder clock(Clock clock) {
      this.clock = clock;
      return this;
    }

    public AccessTokenSupplier build() {
      requireNonNull(grantType, "grant type");
      return new AccessTokenSupplier(url, headers, createBody(), clock, httpClient);
    }

    private byte[] createBody() {
      var body = new StringBuilder("grant_type=").append(grantType);
      if (!scopes.isEmpty()) {
        body.append("&").append("scope=").append(URLEncoder.encode(String.join(" ", scopes), UTF_8));
      }
      return body.toString().getBytes();
    }
  }

  public static class AccessFailed extends RuntimeException {
    public AccessFailed(String message, Throwable cause) {
      super(message, cause);
    }
    public AccessFailed(String message) {
      super(message);
    }
  }

}
