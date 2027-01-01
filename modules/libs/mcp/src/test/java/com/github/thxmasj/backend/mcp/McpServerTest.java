package com.github.thxmasj.backend.mcp;

import static com.github.thxmasj.backend.core.BuiltinEventTypes.EventsRolledBack;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.Request;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.pathEntityId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.pathMessageId;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Listener;
import com.github.thxmasj.backend.core.Listener.Change;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.test.Init;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.Masking;
import com.github.thxmasj.backend.http.inbox.AccessTokenVerifier.AccessToken;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest.Rollback;
import com.github.thxmasj.backend.http.inbox.HttpServer;
import com.github.thxmasj.backend.http.inbox.NettyHttpServer;
import com.github.thxmasj.backend.http.inbox.ResponseEventType;
import com.github.thxmasj.backend.http.outbox.JdkHttpClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/// Runs an application and its MCP server against the test database, with an agent calling the tools over HTTP
@Tag("database")
public class McpServerTest {

  private static final JsonMapper mapper = JsonMapper.builder().build();

  /// An application placing orders, by a `PUT` with the order number, which a `DELETE` rolls back, for the users of
  /// access tokens with the scope `orders`
  enum OrderStates implements State {Placed, Cancelled}

  record Order(String item, int quantity) {}

  record Placed(String orderNumber, String item, int quantity, String placedBy) {}

  static final EntityType Orders = EntityType.of("Order", UUID.fromString("6c0f2d8e-3a51-4b7c-9e24-1d8f5a3c7b90"), McpServerTest::orderTransitions);
  static final EventType<Order, Order> OrderPlaced = EventType.of("Order placed", UUID.fromString("0b7e4c2a-9d63-4f18-a5e1-7c3b9d2f6e84"), DataType.json(Order.class));
  static final EventType<Void, Void> OrderLookedUp = EventType.of("Order looked up", UUID.fromString("4e2a8f6c-1b9d-4c37-8a05-3f7d1e9b2c68"));
  static final ResponseEventType<Placed> OrderPlacedResponse = new ResponseEventType<>("Order placed response", UUID.fromString("9a3d7b1e-5c2f-4e86-b0d4-6f1a8c3e5d27"), DataType.json(Placed.class));

  private static final String ordersScope = "orders";
  /// The tokens the application accepts, which the MCP server gets by exchanging the agents' tokens
  private static final Map<String, AccessToken> accessTokens = Map.of(
      "token-of-ada", new AccessToken("ada", "mcp-server", List.of(ordersScope), null, null),
      "token-of-bob", new AccessToken("bob", "mcp-server", List.of("profile"), null, null),
      // Exchanged with fewer scopes than asked for, as an authorization server may
      "token-of-gil", new AccessToken("gil", "mcp-server", List.of("profile"), null, null),
      // Exchanged without the scope shipping of the agent's token, as the authorization server doesn't let it reach the
      // application
      "token-of-ivy", new AccessToken("ivy", "mcp-server", List.of(ordersScope), null, null)
  );
  /// When the agents' tokens were issued, before the test
  private static final java.time.Instant issuedBefore = java.time.Instant.now().minus(Duration.ofHours(1));
  /// The tokens the agents get for the MCP server. The authorization server refuses to exchange Eve's, as if it were
  /// revoked, refuses Hal's as a request it doesn't take, as if the token weren't issued for the MCP server's client,
  /// refuses every scope of Dan's for the application, is unavailable when it gets Cy's, as if it were
  /// restarting behind a proxy, and refuses Fay's with a body of a proxy in front, without an error of OAuth.
  /// It exchanges Jo's for a token bound to a key by DPoP, refuses Lee's with invalid_grant, as revoked, and Kim's,
  /// also a new one, with invalid_grant by its policy, as if the MCP server weren't allowed to act for Kim. A token
  /// whose name ends with `-renewed` is issued when it is verified, as a new token of the agent, got after the challenge.
  private static final Map<String, AccessToken> agentTokens = Map.ofEntries(
      Map.entry("agent-token-of-ada", new AccessToken("ada", "agent", List.of(ordersScope), null, issuedBefore)),
      Map.entry("agent-token-of-bob", new AccessToken("bob", "agent", List.of("profile"), null, issuedBefore)),
      Map.entry("agent-token-of-eve", new AccessToken("eve", "agent", List.of(ordersScope), null, issuedBefore)),
      Map.entry("agent-token-of-cy", new AccessToken("cy", "agent", List.of(ordersScope), null, issuedBefore)),
      Map.entry("agent-token-of-dan", new AccessToken("dan", "agent", List.of(ordersScope), null, issuedBefore)),
      Map.entry("agent-token-of-fay", new AccessToken("fay", "agent", List.of(ordersScope), null, issuedBefore)),
      Map.entry("agent-token-of-gil", new AccessToken("gil", "agent", List.of(ordersScope), null, issuedBefore)),
      Map.entry("agent-token-of-hal", new AccessToken("hal", "agent", List.of(ordersScope), null, issuedBefore)),
      Map.entry("agent-token-of-ivy", new AccessToken("ivy", "agent", List.of(ordersScope, "shipping"), null, issuedBefore)),
      Map.entry("agent-token-of-jo", new AccessToken("jo", "agent", List.of(ordersScope), null, issuedBefore)),
      Map.entry("agent-token-of-kim", new AccessToken("kim", "agent", List.of(ordersScope), null, issuedBefore)),
      Map.entry("agent-token-of-kim-renewed", new AccessToken("kim", "agent", List.of(ordersScope), null, issuedBefore)),
      Map.entry("agent-token-of-lee", new AccessToken("lee", "agent", List.of(ordersScope), null, issuedBefore))
  );
  /// The tokens the authorization server refuses with invalid_grant
  private static final List<String> invalidGrants = List.of("agent-token-of-kim", "agent-token-of-kim-renewed", "agent-token-of-lee");
  /// How many times the protected MCP servers verified each agent's token
  private static final Map<String, java.util.concurrent.atomic.AtomicInteger> verifications = new java.util.concurrent.ConcurrentHashMap<>();
  /// The forms of the token exchanges the authorization server received, last first
  private static final java.util.Deque<Map<String, String>> exchanges = new java.util.concurrent.ConcurrentLinkedDeque<>();

  static final HttpInboxRequest<Order> PlaceOrder = HttpInboxRequest
      .matching(Method.PUT, "/orders/{orderNumber}")
      .contentParser(HttpInbox.jsonParser(Order.class))
      .deduplicateOn(pathMessageId("orderNumber"))
      .authorizer(HttpInbox.bearerToken(t -> Optional.ofNullable(accessTokens.get(t)), "orders", (_, t) -> Optional.of(t.subject()), ordersScope))
      .process(OrderPlaced, Orders, r -> r.body(), newEntity())
      .response(OrderPlacedResponse, c -> new HttpResponse<>(
          201,
          "Created",
          Headers.of("Content-Type", "application/json", "X-Correlation-Id", c.correlationId()),
          mapper.writeValueAsBytes(c.input())
      ))
      .rollback(Rollback
          .matching(Method.DELETE, "/orders/{orderNumber}")
          .noContent()
          .deduplicateOn(pathMessageId("orderNumber"))
          .authorizer(HttpInbox.bearerToken(t -> Optional.ofNullable(accessTokens.get(t)), "orders", (_, t) -> Optional.of(t.subject()), ordersScope)))
      .build("PlaceOrder", UUID.fromString("2f6c9a3e-8d14-4b70-9e5a-1c7b3d8f0e26"));
  static final EventType<Void, Void> OrderShipped = EventType.of("Order shipped", UUID.fromString("e3a1c7f5-2b8d-4e69-9c04-7f1d3b5a8e26"));
  /// Authorized by an authorizer which doesn't describe the scope it requires, so that the tool names none
  static final HttpInboxRequest<Void> ShipOrder = HttpInboxRequest
      .matching(Method.POST, "/orders/{orderId}/shipment")
      .noContent()
      .authorizer((request, content) -> HttpInbox.<Void>bearerToken(t -> Optional.ofNullable(accessTokens.get(t)), "orders", (_, t) -> Optional.of(t.subject()), "shipping").apply(request, content))
      .process(OrderShipped, Orders, pathEntityId("orderId"))
      .build("ShipOrder", UUID.fromString("4c9e2a7d-6f1b-4d83-a5e0-2b8f7c3d1e94"));
  /// Answered with a body which isn't JSON, and not authorized
  static final HttpInboxRequest<Void> LookUpOrder = HttpInboxRequest
      .matching(Method.GET, "/orders/{orderId}")
      .noContent()
      .process(OrderLookedUp, Orders, pathEntityId("orderId"))
      .build("LookUpOrder", UUID.fromString("7d1b5e9f-2a6c-4f38-8b07-4e9c2a6d1f53"));

  /// Answered with a secret, which the application masks in its event log, and the location of the key
  enum KeyStates implements State {Issued}

  static final EntityType Keys = EntityType.of("Key", UUID.fromString("3c8e1a5f-7b2d-4e96-a1c4-5d9f2b7e3a08"), McpServerTest::keyTransitions);
  static final EventType<Void, Void> KeyIssued = EventType.of("Key issued", UUID.fromString("8f4b2d6a-1e9c-4a75-b3d8-2c6e9f1a4b57"));
  static final ResponseEventType<String> KeyIssuedResponse = new ResponseEventType<>("Key issued response", UUID.fromString("5b1e9d3c-6a2f-4c84-9e07-8d3a1f5c2b96"), DataType.string());

  static final HttpInboxRequest<Void> IssueKey = HttpInboxRequest
      .matching(Method.POST, "/keys")
      .noContent()
      .masking(Masking.responseBody())
      .process(KeyIssued, Keys, newEntity())
      .response(KeyIssuedResponse, c -> new HttpResponse<>(
          201,
          "Created",
          Headers.of("Content-Type", "application/json", "Location", "/keys/" + c.correlationId()),
          ("{\"secret\": \"" + c.input() + "\"}").getBytes(UTF_8)
      ))
      .build("IssueKey", UUID.fromString("1a7c3e9b-4d2f-4b68-8e15-9f2d6b4a3c71"));

  private static final String schema = UUID.randomUUID().toString();
  /// The events the MCP servers' state machines told their listener, by type, whether stored or not
  private static final java.util.Queue<String> mcpEvents = new java.util.concurrent.ConcurrentLinkedQueue<>();
  private static StateMachine stateMachine;
  private static StateMachine mcpStateMachine;
  private static HttpServer.Listening application;
  private static HttpServer.Listening server;
  private static HttpServer.Listening unreachable;
  private static StateMachine unreachableStateMachine;
  private static HttpServer.Listening protectedServer;
  private static StateMachine protectedStateMachine;
  private static com.sun.net.httpserver.HttpServer authorizationServer;
  private static HttpServer.Listening misconfigured;
  private static StateMachine misconfiguredStateMachine;
  private static HttpServer.Listening withoutAuthorizationServer;
  private static StateMachine withoutAuthorizationServerStateMachine;
  private static final String metadataUrl = "https://mcp.example.com/.well-known/oauth-protected-resource/orders/mcp";
  private static final HttpClient http = HttpClient.newHttpClient();
  private static final AtomicInteger ids = new AtomicInteger();

  private static Map<State, List<TransitionModel<?, ?>>> orderTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(OrderPlaced).to(OrderStates.Placed)
                .assemble(c -> tuple(c.input(), c.correlationId()))
                .trigger(OrderPlacedResponse).with(d -> new Placed("?", d.t1().item(), d.t1().quantity(), d.t2())).on(Request).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t1())
        ),
        OrderStates.Placed, List.of(
            onEvent(EventsRolledBack).to(OrderStates.Cancelled).assembleInput().output(d -> d)
        ),
        OrderStates.Cancelled, List.of()
    );
  }

  private static Map<State, List<TransitionModel<?, ?>>> keyTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(KeyIssued).to(KeyStates.Issued)
                .assemble(_ -> "secret-" + UUID.randomUUID())
                .trigger(KeyIssuedResponse).with(secret -> secret).on(Request).identifiedBy(entityIdFromSession())
                .output()
        ),
        KeyStates.Issued, List.of()
    );
  }

  /// A token endpoint exchanging the agents' tokens of [#agentTokens] for those of [#accessTokens] for the application,
  /// `orders-api`, for the client `mcp-server`, as the identity provider does
  private static com.sun.net.httpserver.HttpServer authorizationServer() throws java.io.IOException {
    var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("localhost", 0), 0);
    server.createContext("/token", exchange -> {
      String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
      Map<String, String> form = new java.util.HashMap<>();
      for (String field : body.split("&")) {
        String[] pair = field.split("=", 2);
        form.put(java.net.URLDecoder.decode(pair[0], UTF_8), java.net.URLDecoder.decode(pair[1], UTF_8));
      }
      exchanges.addFirst(form);
      String subject = form.get("subject_token");
      if ("agent-token-of-cy".equals(subject) || "agent-token-of-fay".equals(subject)) {
        byte[] unavailable = (subject.equals("agent-token-of-cy") ? "Service Unavailable" : "<html>Forbidden</html>").getBytes(UTF_8);
        exchange.sendResponseHeaders(subject.equals("agent-token-of-cy") ? 503 : 403, unavailable.length);
        exchange.getResponseBody().write(unavailable);
        exchange.close();
        return;
      }
      String exchanged = subject != null && !List.of("agent-token-of-eve", "agent-token-of-hal").contains(subject) && !invalidGrants.contains(subject) && agentTokens.containsKey(subject)
          ? subject.substring("agent-".length())
          : null;
      List<String> scopes = form.containsKey("scope") ? List.of(form.get("scope").split(" ")) : List.of();
      String error;
      if (!("Basic " + java.util.Base64.getEncoder().encodeToString("mcp-server:secret".getBytes(UTF_8))).equals(exchange.getRequestHeaders().getFirst("Authorization")))
        error = "invalid_client";
      else if (!"urn:ietf:params:oauth:grant-type:token-exchange".equals(form.get("grant_type")))
        error = "unsupported_grant_type";
      else if ("agent-token-of-hal".equals(subject))
        error = "invalid_request";
      else if (invalidGrants.contains(subject))
        error = "invalid_grant";
      else if (exchanged == null)
        error = "invalid_token";
      else if (!"orders-api".equals(form.get("audience")))
        error = "invalid_target";
      else if (!agentTokens.get(subject).scopes().containsAll(scopes) || subject.equals("agent-token-of-dan"))
        error = "invalid_scope";
      else
        error = null;
      byte[] response = (error != null
          ? "{\"error\": \"" + error + "\"" + (error.equals("invalid_request") ? ", \"error_description\": \"The subject token was not issued for the client\""
              : error.equals("invalid_grant") ? ", \"error_description\": \"The subject token is invalid\"" : "") + "}"
          : "{\"access_token\": \"" + exchanged + "\", \"issued_token_type\": \"urn:ietf:params:oauth:token-type:access_token\", \"token_type\": \""
              + (subject.equals("agent-token-of-jo") ? "DPoP" : "Bearer") + "\", \"expires_in\": 300}"
      ).getBytes(UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(error == null ? 200 : error.equals("invalid_client") ? 401 : 400, response.length);
      exchange.getResponseBody().write(response);
      exchange.close();
    });
    server.start();
    return server;
  }

  private static McpServer.ProtectedResource resource(URI tokenEndpoint, String audience) {
    return new McpServer.ProtectedResource(
        URI.create("https://mcp.example.com/orders/mcp"),
        URI.create("https://idp.example.com"),
        URI.create("https://idp.example.com/.well-known/jwks.json"),
        new McpServer.TokenExchange(tokenEndpoint, "mcp-server", "secret", audience)
    );
  }

  @BeforeAll
  static void setUp() throws java.io.IOException {
    HttpInbox inbox = HttpInbox.of(List.of(PlaceOrder, ShipOrder, LookUpOrder, IssueKey));
    stateMachine = Init.stateMachine(schema, inbox.entityTypes());
    application = new NettyHttpServer(stateMachine, inbox).listen(0);
    var config = new McpServer.Config(URI.create("http://localhost:" + application.port() + "/"), Set.of("https://agent.example.com"), Duration.ofSeconds(5), Optional.empty());
    // Not a protected resource, so with the tools only which require no access token, as far as the application says
    var withoutTokens = HttpInbox.of(List.of(LookUpOrder, IssueKey)).requests();
    var mcpServer = new McpServer("Orders", config, withoutTokens, new JdkHttpClient(), _ -> Optional.empty());
    mcpStateMachine = mcpStateMachine(mcpServer);
    server = new NettyHttpServer(mcpStateMachine, mcpServer.inbox(), McpServerApp.responseTimeout(config)).listen(0);
    // An MCP server of an application which isn't there
    var unreachableConfig = new McpServer.Config(URI.create("http://localhost:" + freePort()), Set.of(), Duration.ofSeconds(5), Optional.empty());
    var unreachableServer = new McpServer("Orders", unreachableConfig, withoutTokens, new JdkHttpClient(), _ -> Optional.empty());
    unreachableStateMachine = mcpStateMachine(unreachableServer);
    unreachable = new NettyHttpServer(unreachableStateMachine, unreachableServer.inbox(), McpServerApp.responseTimeout(unreachableConfig)).listen(0);
    // An MCP server which is a protected resource, telling the agents where to get their tokens and exchanging them
    authorizationServer = authorizationServer();
    URI tokenEndpoint = URI.create("http://localhost:" + authorizationServer.getAddress().getPort() + "/token");
    var protectedConfig = new McpServer.Config(config.applicationUrl(), Set.of(), Duration.ofSeconds(5), Optional.of(resource(tokenEndpoint, "orders-api")));
    var protectedMcpServer = protectedMcpServer(protectedConfig, inbox);
    protectedStateMachine = protectedMcpStateMachine(protectedMcpServer);
    protectedServer = new NettyHttpServer(protectedStateMachine, protectedMcpServer.inbox(), McpServerApp.responseTimeout(protectedConfig)).listen(0);
    // One configured to exchange the tokens for an audience the authorization server doesn't allow it
    var misconfiguredConfig = new McpServer.Config(config.applicationUrl(), Set.of(), Duration.ofSeconds(5), Optional.of(resource(tokenEndpoint, "payments-api")));
    var misconfiguredServer = protectedMcpServer(misconfiguredConfig, inbox);
    misconfiguredStateMachine = protectedMcpStateMachine(misconfiguredServer);
    misconfigured = new NettyHttpServer(misconfiguredStateMachine, misconfiguredServer.inbox(), McpServerApp.responseTimeout(misconfiguredConfig)).listen(0);
    // And one of an authorization server which isn't there
    var withoutAuthorizationServerConfig = new McpServer.Config(config.applicationUrl(), Set.of(), Duration.ofSeconds(5), Optional.of(resource(URI.create("http://localhost:" + freePort() + "/token"), "orders-api")));
    var withoutAuthorizationServerMcpServer = protectedMcpServer(withoutAuthorizationServerConfig, inbox);
    withoutAuthorizationServerStateMachine = protectedMcpStateMachine(withoutAuthorizationServerMcpServer);
    withoutAuthorizationServer = new NettyHttpServer(withoutAuthorizationServerStateMachine, withoutAuthorizationServerMcpServer.inbox(), McpServerApp.responseTimeout(withoutAuthorizationServerConfig)).listen(0);
  }

  /// An MCP server verifying the agents' tokens of [#agentTokens], as it verifies those of the authorization server
  private static McpServer protectedMcpServer(McpServer.Config config, HttpInbox inbox) {
    return new McpServer("Orders", config, inbox.requests(), new JdkHttpClient(), t -> {
      verifications.computeIfAbsent(t, _ -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
      return Optional.ofNullable(agentTokens.get(t))
          .map(token -> t.endsWith("-renewed")
              ? new AccessToken(token.subject(), token.clientId(), token.scopes(), token.jkt(), java.time.Instant.now())
              : token);
    });
  }

  /// The state machine of an MCP server which isn't a protected resource, without a database, as when it is deployed,
  /// with a listener recording its events
  private static StateMachine mcpStateMachine(McpServer mcpServer) {
    return StateMachine.builder(mcpServer.inbox().entityTypes()).listener(mcpListener).build();
  }

  /// The state machine of an MCP server which is a protected resource, of a schema of its own in the test database,
  /// where the refusals of the agents' tokens are stored
  private static StateMachine protectedMcpStateMachine(McpServer mcpServer) {
    return Init.stateMachineBuilder(UUID.randomUUID().toString(), mcpServer.inbox().entityTypes()).listener(mcpListener).build();
  }

  /// Records the events of the MCP servers' state machines
  private static final Listener mcpListener = new Listener() {
    @Override
    public void changeAccepted(String correlationId, List<Change> changes) {
      for (Change change : changes)
        if (change.event() != null)
          mcpEvents.add(change.event().type() + (change.event().stored() ? " (stored)" : ""));
    }
  };

  @AfterAll
  static void tearDown() throws Exception {
    server.close();
    unreachable.close();
    protectedServer.close();
    protectedStateMachine.close();
    misconfigured.close();
    misconfiguredStateMachine.close();
    withoutAuthorizationServer.close();
    withoutAuthorizationServerStateMachine.close();
    authorizationServer.stop(0);
    application.close();
    unreachableStateMachine.close();
    mcpStateMachine.close();
    stateMachine.close();
  }

  private static int freePort() {
    try (var socket = new java.net.ServerSocket(0)) {
      return socket.getLocalPort();
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  /// A response of the MCP server, with its body as JSON, or null if it has none or it isn't JSON
  record Response(int status, java.net.http.HttpHeaders headers, String body) {

    JsonNode json() {
      return Protocol.message(body).map(JsonNode.class::cast).orElse(null);
    }

    JsonNode result() {
      return json().path("result");
    }

    String text() {
      return result().path("content").path(0).path("text").asString();
    }

  }

  private static Response post(HttpServer.Listening server, String body, String... headers) {
    var request = HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/mcp"))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
        .POST(BodyPublishers.ofString(body));
    for (int i = 0; i < headers.length; i += 2)
      request.header(headers[i], headers[i + 1]);
    return send(request.build());
  }

  private static Response send(HttpRequest request) {
    try {
      var response = http.send(request, BodyHandlers.ofString());
      return new Response(response.statusCode(), response.headers(), response.body());
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static Response rpc(HttpServer.Listening server, String method, String params, String... headers) {
    return post(server, """
        {"jsonrpc": "2.0", "id": %d, "method": "%s", "params": %s}
        """.formatted(ids.incrementAndGet(), method, params), headers);
  }

  private static Response call(HttpServer.Listening server, String tool, String arguments, String token) {
    String params = "{\"name\": \"" + tool + "\", \"arguments\": " + arguments + "}";
    return token != null ? rpc(server, "tools/call", params, "Authorization", "Bearer " + token) : rpc(server, "tools/call", params);
  }

  private static Response call(String tool, String arguments, String token) {
    return call(server, tool, arguments, token);
  }

  @Test
  public void initializes() {
    Response response = rpc(server, "initialize", """
        {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "test", "version": "1"}}
        """);
    assertThat(response.status()).isEqualTo(200);
    assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
    assertThat(response.result().path("protocolVersion").asString()).isEqualTo("2025-06-18");
    assertThat(response.result().path("capabilities").path("tools").isObject()).isTrue();
    assertThat(response.result().path("serverInfo").path("name").asString()).isEqualTo("orders-mcp");
    assertThat(response.headers().firstValue("Mcp-Session-Id")).isEmpty();
    // A version the server doesn't speak is answered with the latest it speaks
    Response other = rpc(server, "initialize", "{\"protocolVersion\": \"2024-11-05\"}");
    assertThat(other.result().path("protocolVersion").asString()).isEqualTo(Protocol.versions.getFirst());
    // So is a request without a version, or without parameters
    assertThat(rpc(server, "initialize", "{}").result().path("protocolVersion").asString()).isEqualTo(Protocol.versions.getFirst());
    Response withoutParams = post(server, "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"initialize\"}");
    assertThat(withoutParams.result().path("protocolVersion").asString()).as(withoutParams.body()).isEqualTo(Protocol.versions.getFirst());
    // The client's notification that it is initialized is accepted
    Response initialized = post(server, "{\"jsonrpc\": \"2.0\", \"method\": \"notifications/initialized\"}");
    assertThat(initialized.status()).isEqualTo(202);
    assertThat(initialized.body()).isEmpty();
    assertThat(rpc(server, "ping", "{}").result().isObject()).isTrue();
  }

  @Test
  public void listsTheTools() {
    Response response = rpc(protectedServer, "tools/list", "{}", "MCP-Protocol-Version", "2025-11-25", "Authorization", "Bearer agent-token-of-ada");
    assertThat(response.status()).isEqualTo(200);
    assertThat(response.result().path("tools").valueStream().map(t -> t.path("name").asString()))
        .containsExactly("PlaceOrder", "RollbackPlaceOrder", "ShipOrder", "LookUpOrder", "IssueKey");
  }

  @Test
  public void callsTheApplicationWithATokenExchangedForTheAgentsToken() {
    String orderNumber = UUID.randomUUID().toString();
    int verified = verifications.computeIfAbsent("agent-token-of-ada", _ -> new java.util.concurrent.atomic.AtomicInteger()).get();
    Response response = call(protectedServer, "PlaceOrder", """
        {"orderNumber": "%s", "content": {"item": "Tea", "quantity": 2}}
        """.formatted(orderNumber), "agent-token-of-ada");
    // The agent's token is verified once, so that the authorizer and the scopes of the call agree on it
    assertThat(verifications.get("agent-token-of-ada").get()).isEqualTo(verified + 1);
    assertThat(response.status()).isEqualTo(200);
    assertThat(response.result().path("isError").asBoolean()).isFalse();
    JsonNode placed = response.result().path("structuredContent");
    assertThat(placed.path("item").asString()).isEqualTo("Tea");
    assertThat(placed.path("quantity").asInt()).isEqualTo(2);
    assertThat(mapper.readTree(response.text())).isEqualTo(placed);
    // The token for the application is exchanged for the agent's, with the scopes of the tool
    assertThat(exchanges.getFirst()).containsAllEntriesOf(Map.of(
        "grant_type", "urn:ietf:params:oauth:grant-type:token-exchange",
        "subject_token", "agent-token-of-ada",
        "subject_token_type", "urn:ietf:params:oauth:token-type:access_token",
        "audience", "orders-api",
        "scope", ordersScope
    ));

    // Retried with the same order number, the request is processed once, and the retry gets the same response
    Response retry = call(protectedServer, "PlaceOrder", """
        {"orderNumber": "%s", "content": {"item": "Tea", "quantity": 2}}
        """.formatted(orderNumber), "agent-token-of-ada");
    assertThat(retry.result().path("structuredContent")).as(retry.body()).isEqualTo(placed);
    assertThat(retry.headers().firstValue("X-Correlation-Id")).isNotEqualTo(response.headers().firstValue("X-Correlation-Id"));
    assertThat(placedOrders(orderNumber)).isEqualTo(1);

    // The access tokens are not in the application's event log
    assertThat(allEventData(schema)).noneSatisfy(data -> assertThat(data).contains("token-of-ada"));
    // The MCP server tells the outcomes of the tool calls to its listener, and stores nothing but the refusals of the
    // agents' tokens
    assertThat(mcpEvents).contains(Calls.TokenExchangeRequested.name(), Calls.ToolRequestSent.name(), Calls.ToolResponseReceived.name());
    assertThat(mcpEvents).filteredOn(event -> event.endsWith("(stored)"))
        .allSatisfy(event -> assertThat(event).isIn(TokenRefusals.TokenRefusalRecorded.name() + " (stored)", TokenRefusals.AgentClaimed.name() + " (stored)"));
  }

  @Test
  public void givesTheLocationAndKeepsWhatTheApplicationMasksOutOfTheEventLog() {
    Response response = call("IssueKey", "{}", null);
    assertThat(response.result().path("isError").asBoolean()).as(response.body()).isFalse();
    String secret = response.result().path("structuredContent").path("secret").asString();
    assertThat(secret).startsWith("secret-");
    assertThat(response.text()).matches("201( Created)?\nLocation: /keys/[^\n]+\n\\{\"secret\": \"" + secret + "\"}");
    assertThat(allEventData(schema)).noneSatisfy(data -> assertThat(data).contains(secret));
  }

  @Test
  public void rollsBackARequest() {
    String orderNumber = UUID.randomUUID().toString();
    call(protectedServer, "PlaceOrder", "{\"orderNumber\": \"" + orderNumber + "\", \"content\": {\"item\": \"Tea\", \"quantity\": 1}}", "agent-token-of-ada");
    Response rollback = call(protectedServer, "RollbackPlaceOrder", "{\"orderNumber\": \"" + orderNumber + "\"}", "agent-token-of-ada");
    assertThat(rollback.result().path("isError").asBoolean()).as(rollback.body()).isFalse();
    assertThat(rollback.text()).contains("Rolled back");
  }

  @Test
  public void callsAToolWhichTheApplicationDoesntAuthorizeWithoutATokenExchange() {
    // The authorization server of this MCP server can't be reached, so the call would fail if it exchanged the token
    Response response = call(withoutAuthorizationServer, "LookUpOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-ada");
    assertThat(response.status()).isEqualTo(200);
    // The application answered, as the order doesn't exist
    assertThat(response.text()).as(response.body()).startsWith("400").contains("No such entity");
  }

  @Test
  public void servesToolsWhichTheApplicationAuthorizesOnlyAsAProtectedResource() {
    // Also those whose authorizer doesn't say it requires a token, as the MCP server sends none otherwise
    var config = new McpServer.Config(URI.create("https://orders.example.com"), Set.of(), Duration.ofSeconds(5), Optional.empty());
    assertThatThrownBy(() -> new McpServer("Orders", config, List.of(PlaceOrder, ShipOrder, LookUpOrder)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("The application authorizes the calls of the tools PlaceOrder, RollbackPlaceOrder, ShipOrder, which the MCP server sends a token only as a protected resource: configure MCP_RESOURCE, ");
  }

  @Test
  public void answersAnErrorOfTheApplicationAsAnErrorOfTheTool() {
    // Invalid content, as the application parses it
    Response response = call(protectedServer, "PlaceOrder", "{\"orderNumber\": \"" + UUID.randomUUID() + "\", \"content\": {\"item\": \"Tea\", \"colour\": \"green\"}}", "agent-token-of-ada");
    assertThat(response.status()).isEqualTo(200);
    assertThat(response.result().path("isError").asBoolean()).isTrue();
    assertThat(response.text()).startsWith("400\n").contains("Bad Request");
    assertThat(response.result().has("structuredContent")).isFalse();
  }

  @Test
  public void answersInvalidArgumentsAsAnErrorOfTheTool() {
    Response response = call(protectedServer, "PlaceOrder", "{\"content\": {}}", "agent-token-of-ada");
    assertThat(response.result().path("isError").asBoolean()).isTrue();
    assertThat(response.text()).isEqualTo("The argument orderNumber is required");
    assertThat(mcpEvents).contains(Calls.ToolCallRejected.name());
  }

  @Test
  public void answersAnUnknownToolWithAnError() {
    Response response = call("DeleteEverything", "{}", "token-of-ada");
    assertThat(response.json().path("error").path("code").asInt()).isEqualTo(Protocol.invalidParams);
    assertThat(response.json().path("error").path("message").asString()).isEqualTo("Unknown tool: DeleteEverything");
  }

  @Test
  public void answersAnApplicationWhichCantBeReachedAsAnErrorOfTheTool() {
    Response response = call(unreachable, "LookUpOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", null);
    assertThat(response.status()).isEqualTo(200);
    assertThat(response.result().path("isError").asBoolean()).isTrue();
    assertThat(response.text()).startsWith("The application couldn't be reached");
    assertThat(mcpEvents).contains(Calls.ToolRequestNotSent.name());
  }

  @Test
  public void refusesARequestFromAnOriginItDoesNotAllow() {
    String arguments = "{\"orderId\": \"" + UUID.randomUUID() + "\"}";
    Response refused = post(server, "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"tools/call\", \"params\": {\"name\": \"LookUpOrder\", \"arguments\": " + arguments + "}}", "Origin", "https://evil.example.com");
    assertThat(refused.status()).isEqualTo(403);
    Response allowed = post(server, "{\"jsonrpc\": \"2.0\", \"id\": 1, \"method\": \"tools/list\"}", "Origin", "https://agent.example.com");
    assertThat(allowed.status()).isEqualTo(200);
  }

  @Test
  public void answersWhatIsNotAJsonRpcRequest() {
    assertThat(post(server, "not json").status()).isEqualTo(400);
    assertThat(post(server, "not json").json().path("error").path("code").asInt()).isEqualTo(Protocol.parseError);
    assertThat(rpc(server, "resources/list", "{}").json().path("error").path("code").asInt()).isEqualTo(Protocol.methodNotFound);
    assertThat(rpc(server, "tools/list", "{}", "MCP-Protocol-Version", "1999-01-01").status()).isEqualTo(400);
    // The server opens no stream to the client
    var get = send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/mcp")).header("Accept", "text/event-stream").GET().build());
    assertThat(get.status()).isEqualTo(405);
    var health = send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/health")).GET().build());
    assertThat(health.status()).isEqualTo(200);
  }

  @Test
  public void servesTheMetadataOfTheResource() {
    Response metadata = get(protectedServer, "/.well-known/oauth-protected-resource/orders/mcp");
    assertThat(metadata.status()).isEqualTo(200);
    assertThat(metadata.headers().firstValue("Content-Type")).contains("application/json");
    assertThat(metadata.json()).isEqualTo(mapper.readTree("""
        {
          "resource": "https://mcp.example.com/orders/mcp",
          "authorization_servers": ["https://idp.example.com"],
          "scopes_supported": ["orders"],
          "bearer_methods_supported": ["header"],
          "resource_name": "Orders MCP server"
        }
        """));
    // At the well-known path without the path of the resource too, as a proxy in front may serve the server at another
    assertThat(get(protectedServer, "/.well-known/oauth-protected-resource").json()).isEqualTo(metadata.json());
    // Without a token, as the client reads it to get one
    var post = send(HttpRequest.newBuilder(URI.create("http://localhost:" + protectedServer.port() + "/.well-known/oauth-protected-resource")).POST(BodyPublishers.noBody()).build());
    assertThat(post.status()).isEqualTo(405);
    // An MCP server which isn't a protected resource has none
    assertThat(get(server, "/.well-known/oauth-protected-resource").status()).isEqualTo(404);
  }

  @Test
  public void asksForATokenPointingToTheMetadata() {
    Response initialize = rpc(protectedServer, "initialize", "{\"protocolVersion\": \"2025-11-25\"}");
    assertThat(initialize.status()).isEqualTo(401);
    assertThat(initialize.headers().firstValue("WWW-Authenticate")).contains("Bearer resource_metadata=\"" + metadataUrl + "\"");
    Response toolCall = call(protectedServer, "LookUpOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", null);
    assertThat(toolCall.status()).isEqualTo(401);
    assertThat(toolCall.headers().firstValue("WWW-Authenticate")).contains("Bearer resource_metadata=\"" + metadataUrl + "\"");
    // A token which isn't one for the MCP server is refused as invalid
    Response invalid = rpc(protectedServer, "tools/list", "{}", "Authorization", "Bearer token-of-ada");
    assertThat(invalid.status()).isEqualTo(401);
    assertThat(invalid.headers().firstValue("WWW-Authenticate").orElseThrow())
        .startsWith("Bearer resource_metadata=\"" + metadataUrl + "\", ")
        .contains("error=\"invalid_token\"");
    assertThat(rpc(protectedServer, "tools/list", "{}", "Authorization", "Bearer agent-token-of-ada").status()).isEqualTo(200);
    // The health check needs no token
    assertThat(get(protectedServer, "/health").status()).isEqualTo(200);
  }

  @Test
  public void asksForATokenWithTheScopesOfTheTool() {
    // A token without the scope of the tool isn't exchanged, as the authorization server might issue one with fewer
    // scopes, or refuse with another error than invalid_scope
    String arguments = "{\"orderNumber\": \"" + UUID.randomUUID() + "\", \"content\": {\"item\": \"Tea\", \"quantity\": 1}}";
    int exchanged = exchanges.size();
    Response withoutScope = call(protectedServer, "PlaceOrder", arguments, "agent-token-of-bob");
    assertThat(exchanges).hasSize(exchanged);
    assertThat(withoutScope.status()).isEqualTo(403);
    assertThat(withoutScope.headers().firstValue("WWW-Authenticate").orElseThrow())
        .startsWith("Bearer resource_metadata=\"" + metadataUrl + "\", ")
        .contains("error=\"insufficient_scope\"", "scope=\"profile orders\"");
    assertThat(withoutScope.result().path("isError").asBoolean()).isTrue();
    // With the scope of the agent's token too, so that the client keeps it
    assertThat(mcpEvents).contains(Calls.AccessTokenScopeInsufficient.name());
    // The application refuses a token without the scope of a tool which doesn't name it, which the challenge of the
    // application tells
    Response notShipped = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-ada");
    assertThat(notShipped.status()).isEqualTo(403);
    assertThat(notShipped.headers().firstValue("WWW-Authenticate").orElseThrow())
        .startsWith("Bearer resource_metadata=\"" + metadataUrl + "\", realm=\"orders\"")
        .contains("error=\"insufficient_scope\"", "scope=\"orders shipping\"");
    // The exchange for a tool which names no scopes asks for none, so that the token gets all of the agent's
    assertThat(exchanges.getFirst()).doesNotContainKey("scope");
  }

  @Test
  public void readsTheChallengesOfEveryWwwAuthenticateLineOfTheApplication() {
    var response = Calls.toolResponse(new HttpResponse<>(
        403,
        "Forbidden",
        Headers.of(List.of(
            new Headers.Field("WWW-Authenticate", "DPoP algs=\"ES256\""),
            new Headers.Field("WWW-Authenticate", "Bearer error=\"insufficient_scope\", scope=\"shipping\"")
        )),
        ""
    ));
    assertThat(ResourceMetadata.BearerChallenge.of(response.wwwAuthenticate()).orElseThrow().scopes()).containsExactly("shipping");
  }

  @Test
  public void refusesToolsWhichTheApplicationTakesTokensBoundByDPoPOnlyOf() {
    // The MCP server sends the token it exchanged as a bearer token, which the application would refuse
    var proofs = new com.github.thxmasj.backend.http.inbox.DPoPProofs(URI.create("https://orders.example.com"), java.time.Clock.systemUTC());
    var cancelOrder = HttpInboxRequest
        .matching(Method.DELETE, "/orders/{orderId}")
        .noContent()
        .authorizer(HttpInbox.dpopToken(t -> Optional.ofNullable(accessTokens.get(t)), proofs, "orders", (_, t) -> Optional.of(t.subject()), ordersScope))
        .process(OrderShipped, Orders, pathEntityId("orderId"))
        .build("CancelOrder", UUID.randomUUID());
    var config = new McpServer.Config(URI.create("https://orders.example.com"), Set.of(), Duration.ofSeconds(5), Optional.of(resource(URI.create("https://idp.example.com/token"), "orders-api")));
    assertThatThrownBy(() -> new McpServer("Orders", config, List.of(LookUpOrder, cancelOrder), new JdkHttpClient(), _ -> Optional.empty()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The application takes only tokens bound by DPoP of the calls of the tools CancelOrder, which the MCP server sends a bearer token");
  }

  @Test
  public void answersATokenWhichIsntABearerTokenAsAFailedTokenExchange() {
    // A token bound to a key by DPoP would be refused by the application if sent as a bearer token
    Response failed = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-jo");
    assertThat(failed.status()).isEqualTo(200);
    assertThat(failed.result().path("isError").asBoolean()).isTrue();
    assertThat(failed.text()).isEqualTo("The MCP server couldn't get an access token for the application, so the request wasn't sent: the authorization server answered 200: issued a token of the token_type DPoP, which isn't a bearer token.");
    assertThat(mcpEvents).contains(Calls.TokenExchangeFailed.name());
  }

  @Test
  public void answersARefusalOfScopesTheAgentsTokenHasAsAnErrorOfTheTool() {
    // Another token of the agent wouldn't change the authorization server's refusal, so the client isn't asked for one
    Response refused = call(protectedServer, "PlaceOrder", "{\"orderNumber\": \"" + UUID.randomUUID() + "\", \"content\": {\"item\": \"Tea\", \"quantity\": 1}}", "agent-token-of-dan");
    assertThat(refused.status()).isEqualTo(200);
    assertThat(refused.headers().firstValue("WWW-Authenticate")).isEmpty();
    assertThat(refused.text()).isEqualTo("The MCP server couldn't get an access token for the application, so the request wasn't sent: the authorization server answered 400 invalid_scope.");
    assertThat(mcpEvents).contains(Calls.TokenExchangeFailed.name());
    // Nor of the application, of a scope the agent's token has, but which didn't reach the token exchanged
    Response notShipped = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-ivy");
    assertThat(notShipped.status()).isEqualTo(200);
    assertThat(notShipped.headers().firstValue("WWW-Authenticate")).isEmpty();
    assertThat(notShipped.result().path("isError").asBoolean()).isTrue();
    assertThat(notShipped.text()).startsWith("403");
  }

  @Test
  public void asksForAnotherTokenIfTheAuthorizationServerRefusesTheAgentsToken() {
    // The MCP server verified the token, but not whether it has been revoked since
    Response refused = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-eve");
    assertThat(refused.status()).isEqualTo(401);
    assertThat(refused.headers().firstValue("WWW-Authenticate").orElseThrow())
        .startsWith("Bearer resource_metadata=\"" + metadataUrl + "\", ")
        .contains("error=\"invalid_token\"");
    assertThat(refused.result().path("isError").asBoolean()).isTrue();
    assertThat(mcpEvents).contains(Calls.AccessTokenRefused.name());
  }

  @Test
  public void asksForAnotherTokenIfTheAuthorizationServerAnswersInvalidGrant() {
    // As RFC 6749 says of a grant which is invalid, expired or revoked
    Response refused = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-lee");
    assertThat(refused.status()).isEqualTo(401);
    assertThat(refused.headers().firstValue("WWW-Authenticate").orElseThrow())
        .startsWith("Bearer resource_metadata=\"" + metadataUrl + "\", ")
        .contains("error=\"invalid_token\"");
    assertThat(refused.result().path("isError").asBoolean()).isTrue();
    assertThat(mcpEvents).contains(Calls.AccessTokenRefused.name(), TokenRefusals.TokenRefusalRecorded.name() + " (stored)");
  }

  @Test
  public void answersInvalidGrantOfANewTokenAsAFailedTokenExchange() {
    Response refused = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-kim");
    assertThat(refused.status()).isEqualTo(401);
    // A new token, issued after the challenge, refused too, as the authorization server's policy refuses the agent's
    // tokens, so that the client isn't asked for another again and again
    Response refusedAgain = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-kim-renewed");
    assertThat(refusedAgain.status()).isEqualTo(200);
    assertThat(refusedAgain.headers().firstValue("WWW-Authenticate")).isEmpty();
    assertThat(refusedAgain.result().path("isError").asBoolean()).isTrue();
    // Without the description, which may tell of the MCP server's configuration
    assertThat(refusedAgain.text()).isEqualTo("The MCP server couldn't get an access token for the application, so the request wasn't sent: the authorization server answered 400 invalid_grant.");
    assertThat(mcpEvents).contains(Calls.TokenExchangeFailed.name());
    // A token issued before the challenge, which a client may still send, is answered with it again
    Response refusedOld = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-kim");
    assertThat(refusedOld.status()).isEqualTo(401);
    // but not recorded again within the window, so that the new token is still compared with the first challenge
    assertThat(mcpEvents).contains(TokenRefusals.TokenRefusalRepeated.name());
    Response refusedNewAgain = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-kim-renewed");
    assertThat(refusedNewAgain.status()).isEqualTo(200);
    assertThat(refusedNewAgain.headers().firstValue("WWW-Authenticate")).isEmpty();
  }

  @Test
  public void answersARefusalOfTheScopesOfAToolWhichNamesNoneAsAnErrorOfTheTool() {
    // A token with more scope can't be asked for, as the tool doesn't say which
    Response refused = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-dan");
    assertThat(refused.status()).isEqualTo(200);
    assertThat(refused.headers().firstValue("WWW-Authenticate")).isEmpty();
    assertThat(refused.text()).isEqualTo("The MCP server couldn't get an access token for the application, so the request wasn't sent: the authorization server answered 400 invalid_scope.");
  }

  @Test
  public void answersARefusalWithoutAnErrorOfOAuthAsAnErrorOfTheTool() {
    Response refused = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-fay");
    assertThat(refused.status()).isEqualTo(200);
    assertThat(refused.text()).isEqualTo("The MCP server couldn't get an access token for the application, so the request wasn't sent: the authorization server answered 403.");
  }

  @Test
  public void answersARefusalOfTheScopeOfAToolWhichNamesItAsAnErrorOfTheTool() {
    // The token exchanged has the scope of the tool only, whatever the agent's has, so another token doesn't help
    Response refused = call(protectedServer, "PlaceOrder", "{\"orderNumber\": \"" + UUID.randomUUID() + "\", \"content\": {\"item\": \"Tea\", \"quantity\": 1}}", "agent-token-of-gil");
    assertThat(refused.status()).isEqualTo(200);
    assertThat(refused.headers().firstValue("WWW-Authenticate")).isEmpty();
    assertThat(refused.result().path("isError").asBoolean()).isTrue();
    assertThat(refused.text()).startsWith("403");
  }

  @Test
  public void answersAnUnavailableAuthorizationServerAsAnErrorOfTheToolWhichMayBeCalledAgain() {
    Response unavailable = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-cy");
    assertThat(unavailable.status()).isEqualTo(200);
    assertThat(unavailable.result().path("isError").asBoolean()).isTrue();
    assertThat(unavailable.text()).isEqualTo("The authorization server was unavailable, so the request wasn't sent. The tool may be called again. It answered 503.");
    assertThat(mcpEvents).contains(Calls.AuthorizationServerUnavailable.name());
  }

  @Test
  public void answersATokenExchangeWhichFailsAsAnErrorOfTheTool() {
    Response failed = call(misconfigured, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-ada");
    assertThat(failed.status()).isEqualTo(200);
    assertThat(failed.result().path("isError").asBoolean()).isTrue();
    assertThat(failed.text()).isEqualTo("The MCP server couldn't get an access token for the application, so the request wasn't sent: the authorization server answered 400 invalid_target.");
    assertThat(mcpEvents).contains(Calls.TokenExchangeFailed.name());
    // Not answered with a challenge, as the client would ask for another token, which the authorization server would
    // refuse too
    Response notTaken = call(protectedServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-hal");
    assertThat(notTaken.status()).isEqualTo(200);
    assertThat(notTaken.headers().firstValue("WWW-Authenticate")).isEmpty();
    assertThat(notTaken.text()).isEqualTo("The MCP server couldn't get an access token for the application, so the request wasn't sent: the authorization server answered 400 invalid_request.");

    Response notSent = call(withoutAuthorizationServer, "ShipOrder", "{\"orderId\": \"" + UUID.randomUUID() + "\"}", "agent-token-of-ada");
    assertThat(notSent.status()).isEqualTo(200);
    assertThat(notSent.result().path("isError").asBoolean()).isTrue();
    assertThat(notSent.text()).startsWith("The authorization server couldn't be reached");
    assertThat(mcpEvents).contains(Calls.TokenExchangeNotSent.name());
  }

  private static Response get(HttpServer.Listening server, String path) {
    return send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + path)).GET().build());
  }

  /// The requests of the application with the order number in their path, which it accepted and processed
  private static long placedOrders(String orderNumber) {
    return eventData(schema, HttpInbox.RequestAccepted).stream()
        .filter(data -> data.contains("/orders/" + orderNumber))
        .count();
  }

  /// The data of all the events in a schema, as text
  private static List<String> allEventData(String schemaName) {
    return Init.client().sql("SELECT Data FROM \"" + schemaName + "\".\"Event\"")
        .name("Test.AllEventData")
        .map(row -> {
          byte[] data = row.get("Data", byte[].class);
          return data != null ? new String(data, UTF_8) : "";
        })
        .all()
        .collectList()
        .block();
  }

  /// The data of the events of a type in a schema, as text
  private static List<String> eventData(String schemaName, EventType<?, ?> type) {
    return Init.client().sql("SELECT Data FROM \"" + schemaName + "\".\"Event\" WHERE Type=:type")
        .name("Test.EventData")
        .bind("type", type.id())
        .map(row -> row.get("Data", byte[].class))
        .all()
        .map(data -> data != null ? new String(data, UTF_8) : "")
        .collectList()
        .block();
  }

}
