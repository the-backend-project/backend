package com.github.thxmasj.backend.mcp;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest;
import com.github.thxmasj.backend.http.outbox.HttpClient;
import com.github.thxmasj.backend.http.outbox.JdkHttpClient;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/// The MCP server of an application built with the HTTP inbox: it serves the requests of the application's API as
/// tools to agents, by the Model Context Protocol, and calls the API when an agent calls a tool. Every inbox request of
/// the application which has a description (see [HttpInboxRequest#description()]) is a tool, named after the request,
/// and so is its rollback, if it has one.
///
/// The MCP server is an application of its own, deployed apart from the application it calls. It is a state machine of
/// its own, whose model this class gives: every request it receives is an inbox request, and every tool call an entity,
/// `McpToolCall`, which sends the request the call makes to the application's API and answers with its response. The
/// access token of the agent is passed on to the application, which authorizes the request as it authorizes any. As a
/// [ProtectedResource], the server tells the agents where to get the tokens.
/// Nothing of the model is stored, so the state machine runs without a database (see
/// [StateMachine#builder(java.util.List)]). [McpServerApp] runs it:
///
/// ```java
/// McpServerApp.run("Orders", Api.Inbox, System.getenv());
/// ```
public final class McpServer {

  private final Tools tools;
  private final Calls calls;

  /// @param service            the name of the application, e.g. `Hello world`, after which the server is named to
  ///                           the agents, e.g. "Hello world MCP server"
  /// @param config             where the application is, who may call the tools, and where the agents get their tokens
  /// @param applicationRequests the inbox requests of the application, of which those with a description are tools
  /// @throws IllegalArgumentException if two tools have the same name
  public McpServer(String service, Config config, Collection<? extends HttpInboxRequest<?>> applicationRequests) {
    this(service, config, applicationRequests, new JdkHttpClient());
  }

  /// @param forwarder the HTTP client the requests to the application are sent with
  McpServer(String service, Config config, Collection<? extends HttpInboxRequest<?>> applicationRequests, HttpClient forwarder) {
    Objects.requireNonNull(service, "service");
    Objects.requireNonNull(config, "config");
    this.tools = Tools.of(applicationRequests);
    this.calls = new Calls(service, config, tools, forwarder);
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

  /// Where the application is, who may call the tools, and where the agents get their access tokens
  ///
  /// @param applicationUrl the URL of the application's API, to which the paths of the requests are appended, e.g.
  ///                       `https://orders.example.com`
  /// @param allowedOrigins the origins of the web pages which may call the tools, e.g. `https://agent.example.com`.
  ///                       A request with an `Origin` of none of them is refused, as one of a site the user visits
  ///                       mustn't call them. A client which isn't a browser sends no `Origin`.
  /// @param toolTimeout    how long the application may take to respond to the request of a tool call, after which
  ///                       the call is answered as an error, as whether the request was processed is unknown
  /// @param protectedResource the MCP server as a protected resource, whose metadata tells the agents where to get
  ///                          their access tokens, or empty if it isn't one, e.g. as the application's requests need
  ///                          no token
  public record Config(URI applicationUrl, Set<String> allowedOrigins, Duration toolTimeout, Optional<ProtectedResource> protectedResource) {

    public Config {
      String base = applicationUrl.toString();
      applicationUrl = URI.create(base.endsWith("/") ? base.substring(0, base.length() - 1) : base);
      allowedOrigins = Set.copyOf(allowedOrigins);
      if (toolTimeout.isNegative() || toolTimeout.isZero())
        throw new IllegalArgumentException("The tool timeout must be positive");
      Objects.requireNonNull(protectedResource, "protectedResource");
    }

    /// The configuration of the environment variables `APPLICATION_URL` and `MCP_*`
    public static Config fromEnvironment(Map<String, String> env) {
      String url = env.get("APPLICATION_URL");
      if (url == null || url.isBlank())
        throw new IllegalArgumentException("Environment variable APPLICATION_URL is required");
      String resource = env.getOrDefault("MCP_RESOURCE", "").trim();
      List<String> authorizationServers = list(env.get("MCP_AUTHORIZATION_SERVERS"));
      if (resource.isEmpty() != authorizationServers.isEmpty())
        throw new IllegalArgumentException("Environment variables MCP_RESOURCE and MCP_AUTHORIZATION_SERVERS are required together");
      return new Config(
          URI.create(url),
          Set.copyOf(list(env.get("MCP_ALLOWED_ORIGINS"))),
          Duration.parse(env.getOrDefault("MCP_TOOL_TIMEOUT", "PT25S")),
          resource.isEmpty()
              ? Optional.empty()
              : Optional.of(new ProtectedResource(URI.create(resource), authorizationServers.stream().map(URI::create).toList()))
      );
    }

    private static List<String> list(String commaSeparated) {
      return commaSeparated == null
          ? List.of()
          : Arrays.stream(commaSeparated.split(",")).map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
    }

  }

  /// The MCP server as an OAuth 2.0 protected resource (RFC 9728), as the authorization of MCP describes it. The server
  /// serves the metadata of the resource, by which an agent finds the authorization servers to get an access token
  /// from, and answers a request without a token with 401 and a challenge pointing to the metadata.
  ///
  /// An agent asks for a token for the resource identifier (RFC 8707), so the tokens have it as their audience. The
  /// application, to which the MCP server passes them on, then accepts the audience too, e.g. with an
  /// [com.github.thxmasj.backend.http.inbox.AccessTokenVerifier] of both its own audience and the resource identifier:
  /// the MCP server and the application together are the resource the token is for.
  ///
  /// @param resource             the resource identifier: the URL the agents connect to the MCP server at, e.g.
  ///                             `https://mcp.orders.example.com/mcp`
  /// @param authorizationServers the issuer identifiers of the authorization servers the tokens are got from, e.g.
  ///                             `https://idp.example.com`
  public record ProtectedResource(URI resource, List<URI> authorizationServers) {

    public ProtectedResource {
      Objects.requireNonNull(resource, "resource");
      if (!resource.isAbsolute() || !List.of("https", "http").contains(resource.getScheme()) || resource.getRawAuthority() == null)
        throw new IllegalArgumentException("The resource identifier must be an http or https URL: " + resource);
      if (resource.getRawFragment() != null)
        throw new IllegalArgumentException("The resource identifier must not have a fragment: " + resource);
      authorizationServers = List.copyOf(authorizationServers);
      if (authorizationServers.isEmpty())
        throw new IllegalArgumentException("The resource needs an authorization server");
    }

    /// The URL of the metadata: the well-known path inserted between the host and the path of the resource
    /// identifier (RFC 9728 section 3.1)
    URI metadataUrl() {
      String path = resource.getRawPath() == null || resource.getRawPath().equals("/") ? "" : resource.getRawPath();
      String query = resource.getRawQuery() != null ? "?" + resource.getRawQuery() : "";
      return URI.create(resource.getScheme() + "://" + resource.getRawAuthority() + ResourceMetadata.Path + path + query);
    }

  }

  /// The names of the tools, in the order of the inbox requests, e.g. to check which requests are served
  List<String> toolNames() {
    return tools.all().stream().map(Tools.Tool::name).toList();
  }

}
