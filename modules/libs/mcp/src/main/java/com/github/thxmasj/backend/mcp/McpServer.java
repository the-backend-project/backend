package com.github.thxmasj.backend.mcp;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.http.inbox.AccessToken;
import com.github.thxmasj.backend.http.inbox.AccessTokenVerifier;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest;
import com.github.thxmasj.backend.http.outbox.HttpClient;
import com.github.thxmasj.backend.http.outbox.JdkHttpClient;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/// The MCP server of an application built with the HTTP inbox: it serves the requests of the application's API as
/// tools to agents, by the Model Context Protocol, and calls the API when an agent calls a tool. Every inbox request of
/// the application which has a description (see [HttpInboxRequest#description()]) is a tool, named after the request,
/// and so is its rollback, if it has one.
///
/// The MCP server is an application of its own, deployed apart from the application it calls. It is a state machine of
/// its own, whose model this class gives: every request it receives is an inbox request, and every tool call an entity,
/// `McpToolCall`, which sends the request the call makes to the application's API and answers with its response. As a
/// [ProtectedResource], the server tells the agents where to get their access tokens, verifies them, and exchanges the
/// token of a tool call for one for the application, which authorizes the request as it authorizes any.
/// Nothing of the model is stored but, of a protected resource, when the server last asked each agent for a new token,
/// as the authorization server refused its token, so that the state machine of a server which isn't one runs without a
/// database (see [StateMachine#builder(java.util.List)]). [McpServerApp] runs it:
///
/// ```java
/// McpServerApp.run("Orders", Api.Inbox, args, System.getenv());
/// ```
public final class McpServer {

  private final Tools tools;
  private final Calls calls;

  /// @param service            the name of the application, e.g. `Hello world`, after which the server is named to
  ///                           the agents, e.g. "Hello world MCP server"
  /// @param config             where the application is, who may call the tools, and where the agents get their tokens
  /// @param applicationRequests the inbox requests of the application, of which those with a description are tools
  /// @throws IllegalArgumentException if two tools have the same name, or the server isn't a protected resource but a
  ///                                  tool requires an access token, which it would then call the application without
  public McpServer(String service, Config config, Collection<? extends HttpInboxRequest<?>> applicationRequests) {
    this(
        service,
        config,
        applicationRequests,
        new JdkHttpClient(),
        config.protectedResource().map(McpServer::verifier).orElse(_ -> Optional.empty())
    );
  }

  /// @param forwarder the HTTP client the requests to the application and the authorization server are sent with
  /// @param verify    the claims of an access token of an agent, or empty if it is invalid or expired
  McpServer(
      String service,
      Config config,
      Collection<? extends HttpInboxRequest<?>> applicationRequests,
      HttpClient forwarder,
      Function<String, Optional<AccessToken>> verify
  ) {
    Objects.requireNonNull(service, "service");
    Objects.requireNonNull(config, "config");
    this.tools = Tools.of(applicationRequests);
    // The MCP server sends the application the token it exchanged as a bearer token, so the application would refuse
    // every call of them
    List<String> dpopOnly = tools.all().stream().filter(tool -> !tool.bearerToken()).map(Tools.Tool::name).toList();
    if (!dpopOnly.isEmpty())
      throw new IllegalArgumentException(
          "The application takes only tokens bound by DPoP of the calls of the tools " + String.join(", ", dpopOnly)
              + ", which the MCP server sends a bearer token"
      );
    if (config.protectedResource().isEmpty()) {
      // Only a protected resource sends the application a token, so the application would refuse every call of them
      List<String> authorized = tools.all().stream().filter(Tools.Tool::authorized).map(Tools.Tool::name).toList();
      if (!authorized.isEmpty())
        throw new IllegalArgumentException(
            "The application authorizes the calls of the tools " + String.join(", ", authorized) + ", which the MCP server"
                + " sends a token only as a protected resource: configure " + String.join(", ", Config.protectedResourceVariables)
        );
    }
    this.calls = new Calls(service, config, tools, forwarder, verify);
  }

  /// Verifies the tokens of the agents with the keys of the authorization server, fetched when they are needed, as
  /// tokens of the authorization server for the resource
  private static Function<String, Optional<AccessToken>> verifier(ProtectedResource resource) {
    return AccessTokenVerifier.fetchingKeys(
        resource.jwksUri(),
        resource.authorizationServer(),
        resource.resource().toString(),
        Clock.systemUTC()
    )::verify;
  }

  /// The inbox of the MCP server's state machine, whose entity types the state machine is created with. Its requests
  /// trigger events on the tool calls and the other messages, which the state machine thereby runs too.
  public HttpInbox inbox() {
    return calls.inbox();
  }

  /// The entity type of the tool calls, e.g. to draw their state diagram
  public EntityType toolCallEntityType() {
    return calls.toolCall();
  }

  /// Where the application is, who may call the tools, and how the tool calls are authorized
  ///
  /// @param applicationUrl the URL of the application's API, to which the paths of the requests are appended, e.g.
  ///                       `https://orders.example.com`. Of a protected resource, which sends the application the
  ///                       tokens it exchanged, an https URL, or http on localhost.
  /// @param allowedOrigins the origins of the web pages which may call the tools, e.g. `https://agent.example.com`.
  ///                       A request with an `Origin` of none of them is refused, as one of a site the user visits
  ///                       mustn't call them. A client which isn't a browser sends no `Origin`.
  /// @param toolTimeout    how long the application may take to respond to the request of a tool call, after which
  ///                       the call is answered as an error, as whether the request was processed is unknown
  /// @param protectedResource the MCP server as a protected resource, which requires an access token of the agents
  ///                          and exchanges it for one for the application, or empty if it isn't one, as the
  ///                          application's requests need no token
  public record Config(URI applicationUrl, Set<String> allowedOrigins, Duration toolTimeout, Optional<ProtectedResource> protectedResource) {

    public Config {
      String base = applicationUrl.toString();
      applicationUrl = URI.create(base.endsWith("/") ? base.substring(0, base.length() - 1) : base);
      allowedOrigins = Set.copyOf(allowedOrigins);
      if (toolTimeout.isNegative() || toolTimeout.isZero())
        throw new IllegalArgumentException("The tool timeout must be positive");
      Objects.requireNonNull(protectedResource, "protectedResource");
      // Of a protected resource only, as the MCP server sends the application no token otherwise
      if (protectedResource.isPresent())
        requireHttps(applicationUrl, "The URL of the application, which the tokens exchanged for the agents' are sent to,");
    }

    /// The names of the environment variables of a protected resource, which are given all or none
    static final List<String> protectedResourceVariables = List.of(
        "MCP_RESOURCE",
        "MCP_AUTHORIZATION_SERVER",
        "MCP_JWKS_URI",
        "MCP_TOKEN_ENDPOINT",
        "MCP_CLIENT_ID",
        "MCP_CLIENT_SECRET",
        "MCP_APPLICATION_AUDIENCE"
    );

    /// The configuration of the environment variables `APPLICATION_URL` and `MCP_*`
    public static Config fromEnvironment(Map<String, String> env) {
      String url = env.get("APPLICATION_URL");
      if (url == null || url.isBlank())
        throw new IllegalArgumentException("Environment variable APPLICATION_URL is required");
      List<String> given = protectedResourceVariables.stream().filter(name -> !value(env, name).isEmpty()).toList();
      if (!given.isEmpty() && given.size() < protectedResourceVariables.size())
        throw new IllegalArgumentException("Environment variables " + String.join(", ", protectedResourceVariables) + " are required together");
      return new Config(
          URI.create(url),
          Set.copyOf(list(env.get("MCP_ALLOWED_ORIGINS"))),
          Duration.parse(env.getOrDefault("MCP_TOOL_TIMEOUT", "PT25S")),
          given.isEmpty()
              ? Optional.empty()
              : Optional.of(new ProtectedResource(
                  URI.create(value(env, "MCP_RESOURCE")),
                  URI.create(value(env, "MCP_AUTHORIZATION_SERVER")),
                  URI.create(value(env, "MCP_JWKS_URI")),
                  new TokenExchange(
                      URI.create(value(env, "MCP_TOKEN_ENDPOINT")),
                      value(env, "MCP_CLIENT_ID"),
                      value(env, "MCP_CLIENT_SECRET"),
                      value(env, "MCP_APPLICATION_AUDIENCE")
                  )
              ))
      );
    }

    private static String value(Map<String, String> env, String name) {
      return env.getOrDefault(name, "").trim();
    }

    private static List<String> list(String commaSeparated) {
      return commaSeparated == null
          ? List.of()
          : Arrays.stream(commaSeparated.split(",")).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
    }

  }

  /// The MCP server as an OAuth 2.0 protected resource (RFC 9728), as the authorization of MCP describes it. The server
  /// serves the metadata of the resource, by which an agent finds the authorization server to get an access token
  /// from, and requires the token of every request to the MCP endpoint, answering a request without a valid one with
  /// 401 and a challenge pointing to the metadata.
  ///
  /// An agent asks for a token for the resource identifier (RFC 8707), so the tokens have it as their audience, and the
  /// server accepts only those. It never passes a token on, as the authorization of MCP forbids: a tool call exchanges
  /// the agent's token for a token for the application, on behalf of the same user, by the token exchange of RFC 8693
  /// (see [TokenExchange]).
  ///
  /// @param resource            the resource identifier: the URL the agents connect to the MCP server at, e.g.
  ///                            `https://mcp.orders.example.com/mcp`
  /// @param authorizationServer the issuer identifier of the authorization server the tokens are got from, e.g.
  ///                            `https://idp.example.com`
  /// @param jwksUri             where the keys of the authorization server are, which the tokens are verified with, e.g.
  ///                            `https://idp.example.com/.well-known/jwks.json`
  /// @param tokenExchange       how the tokens of the tool calls are exchanged for tokens for the application
  public record ProtectedResource(URI resource, URI authorizationServer, URI jwksUri, TokenExchange tokenExchange) {

    public ProtectedResource {
      requireHttps(resource, "The resource identifier, which the agents send their tokens to,");
      if (resource.getRawFragment() != null)
        throw new IllegalArgumentException("The resource identifier must not have a fragment: " + resource);
      requireHttps(authorizationServer, "The issuer identifier of the authorization server");
      requireHttps(jwksUri, "The keys of the authorization server, which the tokens are verified with,");
      Objects.requireNonNull(tokenExchange, "tokenExchange");
    }

    /// The URL of the metadata: the well-known path inserted between the host and the path of the resource
    /// identifier (RFC 9728 section 3.1)
    URI metadataUrl() {
      String path = resource.getRawPath() == null || resource.getRawPath().equals("/") ? "" : resource.getRawPath();
      String query = resource.getRawQuery() != null ? "?" + resource.getRawQuery() : "";
      return URI.create(resource.getScheme() + "://" + resource.getRawAuthority() + ResourceMetadata.Path + path + query);
    }

  }

  /// How the MCP server exchanges the access token of a tool call for one for the application, at the token endpoint of
  /// the authorization server, by the token exchange grant of RFC 8693: as a client of its own, authenticated with its
  /// secret by HTTP Basic, which may exchange tokens for the audience. The token for the application is of the same
  /// user, has the scopes the tool requires, or all of those of the agent's token if the tool names none, and names the
  /// MCP server as its actor, `act`.
  ///
  /// @param tokenEndpoint the token endpoint of the authorization server, e.g. `https://idp.example.com/token`
  /// @param clientId      the client id of the MCP server at the authorization server
  /// @param clientSecret  the secret of the MCP server
  /// @param audience      the audience of the tokens the application accepts: its resource identifier or client id,
  ///                      e.g. `https://orders.example.com`
  public record TokenExchange(URI tokenEndpoint, String clientId, String clientSecret, String audience) {

    public TokenExchange {
      requireHttps(tokenEndpoint, "The token endpoint, which the secret and the agents' tokens are sent to,");
      for (var value : Map.of("clientId", clientId, "clientSecret", clientSecret, "audience", audience).entrySet())
        if (value.getValue().isBlank())
          throw new IllegalArgumentException("The " + value.getKey() + " of the token exchange must not be blank");
    }

    /// Without the secret, which mustn't be logged
    @Override
    public String toString() {
      return "TokenExchange[tokenEndpoint=" + tokenEndpoint + ", clientId=" + clientId + ", clientSecret=***, audience=" + audience + "]";
    }

  }

  /// Requires an https URL, or an http one of the host itself, which no one else on the network sees the requests to
  private static void requireHttps(URI url, String what) {
    Objects.requireNonNull(url, what);
    boolean https = url.isAbsolute() && "https".equalsIgnoreCase(url.getScheme()) && url.getHost() != null;
    boolean loopback = url.isAbsolute() && "http".equalsIgnoreCase(url.getScheme()) && url.getHost() != null
        && List.of("localhost", "127.0.0.1", "[::1]").contains(url.getHost().toLowerCase(java.util.Locale.ROOT));
    if (!https && !loopback)
      throw new IllegalArgumentException(what + " must be an https URL, or http on localhost: " + url);
  }

  /// The names of the tools, in the order of the inbox requests, e.g. to check which requests are served
  List<String> toolNames() {
    return tools.all().stream().map(Tools.Tool::name).toList();
  }

}
