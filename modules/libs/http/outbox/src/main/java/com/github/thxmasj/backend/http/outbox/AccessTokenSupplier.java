package com.github.thxmasj.backend.http.outbox;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

import com.github.thxmasj.backend.core.internal.Debug;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import java.net.URI;
import java.net.URLEncoder;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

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
  /// can be used, as none is fetched yet or the one fetched last has expired, can wait for the next one. A sink rather
  /// than a future, as it forgets a request which gives up waiting, which a dependent of a future wouldn't be until
  /// the future completes, so that requests giving up while the token endpoint is unavailable don't pile up.
  private final AtomicReference<Sinks.Empty<Void>> nextFetched = new AtomicReference<>(Sinks.empty());

  private boolean shutDown;

  /// How long the client fetching a token may wait before it sends the request for it, e.g. for a token of its own
  private static final Duration FETCH_MAX_WAIT = Duration.ofSeconds(10);
  private final HttpClient httpClient;
  private final URI url;
  /// The form of a token request, but for the client authentication
  private final String form;
  /// How the client authenticates a token request: with its secret, or with a new client assertion
  private final Authentication authentication;
  /// The key the tokens are bound to by DPoP, or null if they are bearer tokens
  private final DPoPKey dpop;

  private AccessTokenSupplier(
      URI url,
      String form,
      Authentication authentication,
      boolean dpop,
      Clock clock,
      HttpClient httpClient
  ) {
    this.url = url;
    this.form = form;
    this.authentication = authentication;
    this.dpop = dpop ? new DPoPKey(clock) : null;
    this.clock = clock;
    this.httpClient = httpClient;
    scheduleFetch(Duration.ZERO);
  }

  /// How a client authenticates a token request: by the `Authorization` header or by the fields of the form it adds
  private interface Authentication {

    void addTo(Headers.Builder headers, StringBuilder form);

  }


  private void scheduleFetch(Duration duration) {
    if (shutDown)
      return;
    scheduler.schedule(this::fetch, duration.toMillis(), TimeUnit.MILLISECONDS);
  }

  /// Fetches a token, and fetches it once more, with a new proof, if the token endpoint asks for one with its DPoP
  /// nonce
  private void fetch() {
    tokenResponse()
        .flatMap(response -> dpop != null && dpop.nonceRequired(url, response) ? tokenResponse() : Mono.just(response))
        .doOnNext(this::onNext)
        .doOnError(this::onError)
        .block();
  }

  /// The response to a new token request, with a new client assertion and DPoP proof, if the client has them
  private Mono<HttpResponse<byte[]>> tokenResponse() {
    return Mono.defer(() -> {
      var headers = Headers.builder().add("Content-Type", "application/x-www-form-urlencoded");
      var body = new StringBuilder(form);
      authentication.addTo(headers, body);
      if (dpop != null)
        headers.add("DPoP", dpop.proof(Method.POST, url, null));
      return httpClient.exchange(new HttpRequest<>(Method.POST, url, headers.build(), body.toString().getBytes(UTF_8)), FETCH_MAX_WAIT);
    });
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
    // Before the token is set, as a request may use it at once, and as of when it was fetched, not of a later time read
    // when the clock may have moved, which would make a token which is far from expiring be fetched again at once
    Duration refreshIn = Duration.between(clock.instant(), token.expiry().minusSeconds(10));
    cachedToken.set(token);
    // After the token is set, so that a waiter which read the sink before finds either the token or its completion
    nextFetched.getAndSet(Sinks.empty()).tryEmitEmpty();
    scheduleFetch(refreshIn);
  }

  /// The token fetched last, if it hasn't expired, or else the next one fetched, waited for without blocking for at
  /// most the time given, e.g. what is left of the timeout of a request, so that one which can't be sent for want of a
  /// token is told so in time. A token is waited for both before the first one is fetched and while one which has
  /// expired is fetched again. A token bound by DPoP is of no use without a proof, which the [NettyHttpClient] given
  /// the supplier sends with it.
  ///
  /// @param maxWait how long to wait for a token, if there is none which can be used
  /// @return the token, or an [AccessFailed] if none was fetched in time
  public Mono<String> token(Duration maxWait) {
    return accessToken(maxWait).map(AccessToken::token);
  }

  private Mono<AccessToken> accessToken(Duration maxWait) {
    return Mono.defer(() -> {
      // Read before the token, so that a token fetched in between completes it
      Sinks.Empty<Void> next = nextFetched.get();
      AccessToken token = usable();
      if (token != null)
        return Mono.just(token);
      if (!maxWait.isPositive())
        return Mono.fromCallable(this::currentToken);
      return next.asMono()
          .timeout(
              maxWait,
              Mono.error(() -> new AccessFailed("No access token fetched from " + url + " within " + maxWait))
          )
          .then(Mono.fromCallable(this::currentToken));
    });
  }

  /// The headers which authorize a request with the token, waited for as by [#token(Duration)]: `Authorization` with a
  /// bearer token, or with a token bound by DPoP and `DPoP` with a new proof for the request
  Mono<Map<String, String>> authorization(Method method, URI requestUrl, Duration maxWait) {
    return accessToken(maxWait).map(token -> token.dpop() && dpop != null
        ? Map.of("Authorization", "DPoP " + token.token(), "DPoP", dpop.proof(method, requestUrl, token.token()))
        : Map.of("Authorization", "Bearer " + token.token())
    );
  }

  /// Whether the tokens are bound by DPoP, so that a request has the `DPoP` header of [#authorization] as well
  boolean dpop() {
    return dpop != null;
  }

  /// Keeps the DPoP nonce of the response of a server, and tells whether the request is to be sent again with a new
  /// proof, as the server refused it for want of the nonce
  boolean nonceRequired(URI requestUrl, HttpResponse<byte[]> response) {
    return dpop != null && dpop.nonceRequired(requestUrl, response);
  }

  /// The token fetched last, or null if none is fetched yet or it has expired
  private AccessToken usable() {
    AccessToken token = cachedToken.get();
    return token != null && clock.instant().isBefore(token.expiry()) ? token : null;
  }

  /// The token fetched last, at once, without waiting for one to be fetched
  ///
  /// @throws AccessFailed if no token has been fetched yet, or the one fetched last has expired, as fetching a new one
  ///                      failed
  public String current() {
    return currentToken().token();
  }

  private AccessToken currentToken() {
    AccessToken token = cachedToken.get();
    if (token == null)
      throw new AccessFailed("No access token fetched yet from " + url);
    if (!clock.instant().isBefore(token.expiry()))
      throw new AccessFailed("The access token from " + url + " expired at " + token.expiry());
    return token;
  }

  /// The token fetched last, if it hasn't expired, or else the next one fetched, waited for for up to 10 seconds
  ///
  /// @throws AccessFailed if no token was fetched in time, or the thread was interrupted while it waited
  @Override
  public String get() {
    try {
      return token(Duration.ofSeconds(10)).block();
    } catch (RuntimeException e) {
      if (Exceptions.unwrap(e) instanceof InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AccessFailed("Interrupted while waiting for an access token from " + url, interrupted);
      }
      throw e;
    }
  }

  /// How many wait for the next token, which is none once they have given up
  int waiting() {
    return nextFetched.get().currentSubscriberCount();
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

  /// Builds a supplier of the client credentials grant, RFC 6749 section 4.4, which authenticates with a secret or
  /// with `private_key_jwt`, and may bind its tokens by DPoP
  public static class Builder {

    private final URI url;
    private final HttpClient httpClient;
    private Clock clock = Clock.systemDefaultZone();
    private String grantType;
    private Function<Clock, Authentication> authentication;
    private boolean dpop;
    private String assertionType = ClientAssertions.ExplicitType;
    private final List<String> scopes = new ArrayList<>();

    /// @param uri the token endpoint
    public Builder(HttpClient httpClient, URI uri) {
      this.httpClient = httpClient;
      this.url = uri;
    }

    /// Authenticates with the client id and secret, by HTTP Basic (`client_secret_basic`)
    public Builder clientCredentials(String id, String secret) {
      String authorization = "Basic " + Base64.getEncoder().encodeToString(
          (URLEncoder.encode(id, UTF_8) + ":" + URLEncoder.encode(secret, UTF_8)).getBytes(UTF_8)
      );
      authentication = _ -> (headers, _) -> headers.add("Authorization", authorization);
      return grantType("client_credentials");
    }

    /// Authenticates with a new client assertion for each token request (`private_key_jwt`), signed with the private
    /// key of a JWK, e.g. from the configuration: an RSA key, by its `alg` RS256 or PS256, or by RS256 if it has none,
    /// or an EC key of P-256, by ES256. The assertion has the `kid` of the JWK, if it has one.
    ///
    /// @param audience the `aud` of the assertions: the issuer, as RFC 10070 requires and the identity provider built on
    ///                 the libraries accepts, or the token endpoint for a provider that requires that, e.g. Microsoft
    ///                 Entra ID
    /// @throws IllegalArgumentException if the JWK is not such a private key
    /// @throws NullPointerException     if the client id, key or audience is null
    public Builder privateKeyJwt(String clientId, String jwk, URI audience) {
      requireNonNull(clientId, "client id");
      requireNonNull(jwk, "private key");
      requireNonNull(audience, "audience");
      // Fails at once on a key which can't sign, rather than when the supplier is built
      ClientAssertions.ofJwk(clientId, jwk, audience, assertionType, clock);
      authentication = clock -> assertions(ClientAssertions.ofJwk(clientId, jwk, audience, assertionType, clock));
      return grantType("client_credentials");
    }

    /// Authenticates with a new client assertion for each token request (`private_key_jwt`), signed with a private
    /// key in PEM, PKCS #8 (`-----BEGIN PRIVATE KEY-----`): an RSA key, by RS256, or an EC key of P-256, by ES256
    ///
    /// @param keyId    the `kid` of the assertions, the id the key is registered with, or null for none
    /// @param audience the `aud` of the assertions, as for [#privateKeyJwt(String, String, URI)]
    /// @throws IllegalArgumentException if the PEM is not such a private key
    /// @throws NullPointerException     if the client id, key or audience is null
    public Builder privateKeyJwt(String clientId, String pem, String keyId, URI audience) {
      requireNonNull(clientId, "client id");
      requireNonNull(pem, "private key");
      requireNonNull(audience, "audience");
      // Fails at once on a key which can't sign, rather than when the supplier is built
      ClientAssertions.ofPem(clientId, pem, keyId, audience, assertionType, clock);
      authentication = clock -> assertions(ClientAssertions.ofPem(clientId, pem, keyId, audience, assertionType, clock));
      return grantType("client_credentials");
    }

    /// The `typ` of the client assertions of `private_key_jwt`: the explicit type of RFC 10070,
    /// `client-authentication+jwt`, by default, which the identity provider built on the libraries accepts, or another,
    /// e.g. `JWT`, or none if it is null, for a provider that refuses that type, as one checking the type as Nimbus does
    /// by default may
    public Builder assertionType(String type) {
      this.assertionType = type;
      return this;
    }

    private static Authentication assertions(ClientAssertions assertions) {
      return (_, form) -> form
          .append("&client_assertion_type=").append(URLEncoder.encode(ClientAssertions.Type, UTF_8))
          .append("&client_assertion=").append(assertions.next());
    }

    /// Binds the tokens by DPoP, RFC 9449, to a key pair the supplier generates when it is built and keeps: each token
    /// request has a proof of the key, and the [NettyHttpClient] given the supplier sends a token the endpoint bound,
    /// of the `token_type` `DPoP`, with a new proof for each request. A token of another type is sent as a bearer
    /// token.
    public Builder dpop() {
      this.dpop = true;
      return this;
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
      if (dpop)
        // Fails at once on a token endpoint no proof can be made for, rather than when each token is fetched
        DPoPKey.origin(url);
      return new AccessTokenSupplier(url, createForm(), authentication.apply(clock), dpop, clock, httpClient);
    }

    private String createForm() {
      var body = new StringBuilder("grant_type=").append(grantType);
      if (!scopes.isEmpty()) {
        body.append("&").append("scope=").append(URLEncoder.encode(String.join(" ", scopes), UTF_8));
      }
      return body.toString();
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
