package com.github.thxmasj.backend.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/// The MCP server as a protected resource: where its metadata is, the challenges pointing to it, and its configuration
public class ResourceMetadataTest {

  private static final McpServer.TokenExchange exchange = new McpServer.TokenExchange(
      URI.create("https://idp.example.com/token"),
      "mcp-server",
      "secret",
      "https://orders.example.com"
  );

  private static McpServer.ProtectedResource resource(String identifier) {
    return new McpServer.ProtectedResource(
        URI.create(identifier),
        URI.create("https://idp.example.com"),
        URI.create("https://idp.example.com/.well-known/jwks.json"),
        exchange
    );
  }

  private static final McpServer.ProtectedResource resource = resource("https://mcp.example.com/mcp");
  private static final String parameter = "resource_metadata=\"https://mcp.example.com/.well-known/oauth-protected-resource/mcp\"";

  @Test
  public void insertsTheWellKnownPathBetweenTheHostAndThePath() {
    assertThat(resource.metadataUrl()).hasToString("https://mcp.example.com/.well-known/oauth-protected-resource/mcp");
    assertThat(resource("https://mcp.example.com:8443/orders/mcp").metadataUrl())
        .hasToString("https://mcp.example.com:8443/.well-known/oauth-protected-resource/orders/mcp");
    assertThat(resource("https://mcp.example.com/").metadataUrl()).hasToString("https://mcp.example.com/.well-known/oauth-protected-resource");
    assertThat(resource("http://localhost:8082").metadataUrl()).hasToString("http://localhost:8082/.well-known/oauth-protected-resource");
  }

  @Test
  public void servesTheMetadataAtTheWellKnownPathAndBelow() {
    assertThat(ResourceMetadata.isPath("/.well-known/oauth-protected-resource")).isTrue();
    assertThat(ResourceMetadata.isPath("/.well-known/oauth-protected-resource/mcp")).isTrue();
    assertThat(ResourceMetadata.isPath("/.well-known/oauth-protected-resources")).isFalse();
    assertThat(ResourceMetadata.isPath("/mcp")).isFalse();
  }

  @Test
  public void addsTheMetadataToTheBearerChallengeOfTheApplication() {
    assertThat(ResourceMetadata.withMetadata("Bearer", resource)).isEqualTo("Bearer " + parameter);
    assertThat(ResourceMetadata.withMetadata("Bearer realm=\"orders\", error=\"invalid_token\"", resource))
        .isEqualTo("Bearer " + parameter + ", realm=\"orders\", error=\"invalid_token\"");
    assertThat(ResourceMetadata.withMetadata("bearer realm=\"orders\"", resource))
        .isEqualTo("Bearer " + parameter + ", realm=\"orders\"");
    // The challenges of other schemes are left out, before or after it, as the MCP server accepts bearer tokens only
    assertThat(ResourceMetadata.withMetadata("Bearer error=\"invalid_token\", DPoP algs=\"ES256\"", resource))
        .isEqualTo("Bearer " + parameter + ", error=\"invalid_token\"");
    assertThat(ResourceMetadata.withMetadata("Bearer, DPoP algs=\"ES256\"", resource)).isEqualTo("Bearer " + parameter);
    assertThat(ResourceMetadata.withMetadata("DPoP algs=\"ES256 PS256\", Basic, Bearer error=\"insufficient_scope\", scope=\"orders\", Negotiate abc==", resource))
        .isEqualTo("Bearer " + parameter + ", error=\"insufficient_scope\", scope=\"orders\"");
    // Also of a quoted string with a comma, or a name of a scheme
    assertThat(ResourceMetadata.withMetadata("Basic realm=\"a, Bearer b\", Bearer realm=\"x, y\"", resource))
        .isEqualTo("Bearer " + parameter + ", realm=\"x, y\"");
    // A resource_metadata of the application, as a protected resource of its own, is replaced by the MCP server's
    assertThat(ResourceMetadata.withMetadata("Bearer resource_metadata=\"https://orders.example.com/.well-known/oauth-protected-resource\", error=\"insufficient_scope\", scope=\"orders\"", resource))
        .isEqualTo("Bearer " + parameter + ", error=\"insufficient_scope\", scope=\"orders\"");
    assertThat(ResourceMetadata.withMetadata("DPoP algs=\"ES256\", Bearer error=\"insufficient_scope\", Resource_Metadata = https://orders.example.com/x", resource))
        .isEqualTo("Bearer " + parameter + ", error=\"insufficient_scope\"");
    // A value without a Bearer challenge is kept as it is
    assertThat(ResourceMetadata.withMetadata("DPoP algs=\"ES256\"", resource)).isEqualTo("DPoP algs=\"ES256\"");
    assertThat(ResourceMetadata.withMetadata("BearerX realm=\"orders\"", resource)).isEqualTo("BearerX realm=\"orders\"");
  }

  @Test
  public void readsTheParametersOfTheBearerChallenge() {
    var challenge = ResourceMetadata.BearerChallenge.of("DPoP algs=\"ES256\", Bearer ERROR=insufficient_scope, scope=\" orders  shipping \", error_description=\"a \\\"b\\\"\"").orElseThrow();
    assertThat(challenge.parameter("error")).contains("insufficient_scope");
    assertThat(challenge.scopes()).containsExactly("orders", "shipping");
    assertThat(challenge.parameter("error_description")).contains("a \"b\"");
    assertThat(challenge.parameter("realm")).isEmpty();
    assertThat(challenge.withScopes(List.of("orders", "shipping", "orders:cancel")).withMetadata(resource))
        .isEqualTo("Bearer " + parameter + ", ERROR=insufficient_scope, error_description=\"a \\\"b\\\"\", scope=\"orders shipping orders:cancel\"");
    // Not the parameters of another scheme
    assertThat(ResourceMetadata.BearerChallenge.of("Bearer, DPoP error=\"insufficient_scope\"").orElseThrow().parameter("error")).isEmpty();
    assertThat(ResourceMetadata.BearerChallenge.of("DPoP error=\"insufficient_scope\"")).isEmpty();
  }

  @Test
  public void isConfiguredByTheResourceItsAuthorizationServerAndTheTokenExchange() {
    var env = Map.of(
        "APPLICATION_URL", "https://orders.example.com",
        "MCP_RESOURCE", "https://mcp.example.com/mcp",
        "MCP_AUTHORIZATION_SERVER", "https://idp.example.com",
        "MCP_JWKS_URI", "https://idp.example.com/.well-known/jwks.json",
        "MCP_TOKEN_ENDPOINT", "https://idp.example.com/token",
        "MCP_CLIENT_ID", "mcp-server",
        "MCP_CLIENT_SECRET", "secret",
        "MCP_APPLICATION_AUDIENCE", "https://orders.example.com"
    );
    assertThat(McpServer.Config.fromEnvironment(env).protectedResource()).contains(resource);
    assertThat(McpServer.Config.fromEnvironment(Map.of("APPLICATION_URL", "https://orders.example.com")).protectedResource())
        .isEqualTo(Optional.empty());
    var withoutSecret = new HashMap<>(env);
    withoutSecret.remove("MCP_CLIENT_SECRET");
    assertThatThrownBy(() -> McpServer.Config.fromEnvironment(withoutSecret))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("Environment variables MCP_RESOURCE, MCP_AUTHORIZATION_SERVER, ")
        .hasMessageEndingWith(" are required together");
    assertThatThrownBy(() -> resource("mcp.example.com/mcp")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> resource("https://mcp.example.com/mcp#tools")).isInstanceOf(IllegalArgumentException.class);
    // The secret is never written out, e.g. in a log of the configuration
    assertThat(exchange.toString()).doesNotContain("secret=secret").contains("clientSecret=***");
  }

  @Test
  public void takesTokensAndKeysAndExchangesTokensOnlyOverHttps() {
    // Or on the host itself, which no one else on the network sees the requests to
    assertThat(new McpServer.TokenExchange(URI.create("http://localhost:9000/token"), "mcp-server", "secret", "orders-api").tokenEndpoint())
        .hasToString("http://localhost:9000/token");
    assertThatThrownBy(() -> new McpServer.TokenExchange(URI.create("http://idp.example.com/token"), "mcp-server", "secret", "orders-api"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The token endpoint, which the secret and the agents' tokens are sent to, must be an https URL, or http on localhost: http://idp.example.com/token");
    assertThatThrownBy(() -> new McpServer.ProtectedResource(URI.create("https://mcp.example.com/mcp"), URI.create("https://idp.example.com"), URI.create("http://idp.example.com/.well-known/jwks.json"), exchange))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("The keys of the authorization server, which the tokens are verified with, must be an https URL");
    assertThatThrownBy(() -> resource("http://mcp.example.com/mcp"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("The resource identifier, which the agents send their tokens to, must be an https URL");
    assertThatThrownBy(() -> new McpServer.ProtectedResource(URI.create("https://mcp.example.com/mcp"), URI.create("http://idp.example.com"), URI.create("https://idp.example.com/.well-known/jwks.json"), exchange))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("The issuer identifier of the authorization server must be an https URL");
    // The application, which gets the tokens exchanged, of a protected resource only
    assertThatThrownBy(() -> new McpServer.Config(URI.create("http://orders.internal:8080"), java.util.Set.of(), java.time.Duration.ofSeconds(5), Optional.of(resource)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The URL of the application, which the tokens exchanged for the agents' are sent to, must be an https URL, or http on localhost: http://orders.internal:8080");
    assertThat(new McpServer.Config(URI.create("http://orders.internal:8080"), java.util.Set.of(), java.time.Duration.ofSeconds(5), Optional.empty()).applicationUrl())
        .hasToString("http://orders.internal:8080");
    // The scheme is case-insensitive
    assertThat(new McpServer.TokenExchange(URI.create("HTTPS://idp.example.com/token"), "mcp-server", "secret", "orders-api").tokenEndpoint())
        .hasToString("HTTPS://idp.example.com/token");
  }

}
