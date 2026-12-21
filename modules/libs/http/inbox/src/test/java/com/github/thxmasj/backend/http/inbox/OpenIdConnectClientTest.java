package com.github.thxmasj.backend.http.inbox;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

public class OpenIdConnectClientTest {

  private static final Duration backoff = Duration.ofMillis(10);

  // Not reached, as an invalid secret fails before the provider is discovered
  private final OpenIdConnectClient client = client(URI.create("http://127.0.0.1:1"));

  private static OpenIdConnectClient client(URI issuer) {
    return new OpenIdConnectClient(new OpenIdConnectClient.Config(issuer, "app", null, "openid", URI.create("https://app.example.com/callback")));
  }

  @Test
  public void whenSecretIsNoValidPkceVerifierThenSignInFails() {
    for (String secret : new String[] {null, "too-short", "c0ffee00-1234-4abc-8def-0123456789ab", Secrets.generate() + "/"}) {
      assertThatThrownBy(() -> client.authorizationUrl("state", secret).block())
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("43 to 128 characters");
      assertThatThrownBy(() -> client.tokenRequest("code", secret).block())
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  public void whenProviderIsStartingThenDiscoveryWaitsForIt() throws IOException {
    try (var provider = new Provider(503, 2)) {
      var client = client(provider.issuer());
      client.discover(Duration.ofSeconds(10), backoff).block();
      assertThat(provider.requests.get()).isEqualTo(3);
      assertThat(client.authorizationUrl("state", Secrets.generate()).block().toString())
          .startsWith(provider.issuer() + "/authorize?");
    }
  }

  @Test
  public void whenProviderIsMisconfiguredThenDiscoveryFailsAtOnce() throws IOException {
    try (var provider = new Provider(404, Integer.MAX_VALUE)) {
      assertThatThrownBy(() -> client(provider.issuer()).discover(Duration.ofSeconds(10), backoff).block())
          .hasMessageContaining("status 404");
      assertThat(provider.requests.get()).isEqualTo(1);
    }
  }

  @Test
  public void whenProviderIsUnavailableUntilTheTimeoutThenDiscoveryFails() throws IOException {
    try (var provider = new Provider(503, Integer.MAX_VALUE)) {
      assertThatThrownBy(() -> client(provider.issuer()).discover(Duration.ofMillis(500), backoff).block())
          .hasMessageContaining("was not discovered within 0 s")
          .hasMessageContaining("status 503");
      assertThat(provider.requests.get()).isGreaterThan(1);
    }
  }

  /// A provider which answers its discovery with an error status a number of times, and then with its metadata
  private static final class Provider implements AutoCloseable {

    final AtomicInteger requests = new AtomicInteger();
    private final HttpServer server;

    Provider(int errorStatus, int errors) throws IOException {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      server.createContext("/.well-known/openid-configuration", exchange -> {
        if (requests.incrementAndGet() <= errors) {
          exchange.sendResponseHeaders(errorStatus, -1);
        } else {
          byte[] body = """
              {"issuer": "%1$s", "authorization_endpoint": "%1$s/authorize", "token_endpoint": "%1$s/token", "jwks_uri": "%1$s/jwks.json"}
              """.formatted(issuer()).getBytes(UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
        }
        exchange.close();
      });
      server.start();
    }

    URI issuer() {
      return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @Override
    public void close() {
      server.stop(0);
    }

  }

}
