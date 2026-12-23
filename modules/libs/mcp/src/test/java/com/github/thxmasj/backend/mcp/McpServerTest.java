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
  private static final AccessToken ada = new AccessToken("ada", "agent", List.of(ordersScope), null);
  private static final AccessToken bob = new AccessToken("bob", "agent", List.of("profile"), null);
  private static final Map<String, AccessToken> accessTokens = Map.of("token-of-ada", ada, "token-of-bob", bob);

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
  private static final McpServer.ProtectedResource resource = new McpServer.ProtectedResource(
      URI.create("https://mcp.example.com/orders/mcp"),
      List.of(URI.create("https://idp.example.com"))
  );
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

  @BeforeAll
  static void setUp() {
    HttpInbox inbox = HttpInbox.of(List.of(PlaceOrder, LookUpOrder, IssueKey));
    stateMachine = Init.stateMachine(schema, inbox.entityTypes());
    application = new NettyHttpServer(stateMachine, inbox).listen(0);
    var config = new McpServer.Config(URI.create("http://localhost:" + application.port() + "/"), Set.of("https://agent.example.com"), Duration.ofSeconds(5), Optional.empty());
    var mcpServer = new McpServer("Orders", config, inbox.requests(), new JdkHttpClient());
    mcpStateMachine = mcpStateMachine(mcpServer);
    server = new NettyHttpServer(mcpStateMachine, mcpServer.inbox(), McpServerApp.responseTimeout(config)).listen(0);
    // An MCP server of an application which isn't there
    var unreachableConfig = new McpServer.Config(URI.create("http://localhost:" + freePort()), Set.of(), Duration.ofSeconds(5), Optional.empty());
    var unreachableServer = new McpServer("Orders", unreachableConfig, inbox.requests(), new JdkHttpClient());
    unreachableStateMachine = mcpStateMachine(unreachableServer);
    unreachable = new NettyHttpServer(unreachableStateMachine, unreachableServer.inbox(), McpServerApp.responseTimeout(unreachableConfig)).listen(0);
    // An MCP server which is a protected resource, telling the agents where to get their tokens
    var protectedConfig = new McpServer.Config(config.applicationUrl(), Set.of(), Duration.ofSeconds(5), Optional.of(resource));
    var protectedMcpServer = new McpServer("Orders", protectedConfig, inbox.requests(), new JdkHttpClient());
    protectedStateMachine = mcpStateMachine(protectedMcpServer);
    protectedServer = new NettyHttpServer(protectedStateMachine, protectedMcpServer.inbox(), McpServerApp.responseTimeout(protectedConfig)).listen(0);
  }

  /// The state machine of an MCP server, without a database, as when it is deployed, with a listener recording its
  /// events
  private static StateMachine mcpStateMachine(McpServer mcpServer) {
    return StateMachine.builder(mcpServer.inbox().entityTypes())
        .listener(new Listener() {
          @Override
          public void changeAccepted(String correlationId, List<Change> changes) {
            for (Change change : changes)
              if (change.event() != null)
                mcpEvents.add(change.event().type() + (change.event().stored() ? " (stored)" : ""));
          }
        })
        .build();
  }

  @AfterAll
  static void tearDown() throws Exception {
    server.close();
    unreachable.close();
    protectedServer.close();
    protectedStateMachine.close();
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
    Response response = rpc(server, "tools/list", "{}", "MCP-Protocol-Version", "2025-11-25");
    assertThat(response.status()).isEqualTo(200);
    assertThat(response.result().path("tools").valueStream().map(t -> t.path("name").asString()))
        .containsExactly("PlaceOrder", "RollbackPlaceOrder", "LookUpOrder", "IssueKey");
  }

  @Test
  public void callsTheApplicationWithTheTokenOfTheAgent() {
    String orderNumber = UUID.randomUUID().toString();
    Response response = call("PlaceOrder", """
        {"orderNumber": "%s", "content": {"item": "Tea", "quantity": 2}}
        """.formatted(orderNumber), "token-of-ada");
    assertThat(response.status()).isEqualTo(200);
    assertThat(response.result().path("isError").asBoolean()).isFalse();
    JsonNode placed = response.result().path("structuredContent");
    assertThat(placed.path("item").asString()).isEqualTo("Tea");
    assertThat(placed.path("quantity").asInt()).isEqualTo(2);
    assertThat(mapper.readTree(response.text())).isEqualTo(placed);

    // Retried with the same order number, the request is processed once, and the retry gets the same response
    Response retry = call("PlaceOrder", """
        {"orderNumber": "%s", "content": {"item": "Tea", "quantity": 2}}
        """.formatted(orderNumber), "token-of-ada");
    assertThat(retry.result().path("structuredContent")).as(retry.body()).isEqualTo(placed);
    assertThat(retry.headers().firstValue("X-Correlation-Id")).isNotEqualTo(response.headers().firstValue("X-Correlation-Id"));
    assertThat(placedOrders(orderNumber)).isEqualTo(1);

    // The access token is not in the application's event log
    assertThat(allEventData(schema)).noneSatisfy(data -> assertThat(data).contains("token-of-ada"));
    // The MCP server tells the outcomes of the tool calls to its listener, and stores nothing
    assertThat(mcpEvents).contains(Calls.ToolRequestSent.name(), Calls.ToolResponseReceived.name());
    assertThat(mcpEvents).noneSatisfy(event -> assertThat(event).endsWith("(stored)"));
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
    call("PlaceOrder", "{\"orderNumber\": \"" + orderNumber + "\", \"content\": {\"item\": \"Tea\", \"quantity\": 1}}", "token-of-ada");
    Response rollback = call("RollbackPlaceOrder", "{\"orderNumber\": \"" + orderNumber + "\"}", "token-of-ada");
    assertThat(rollback.result().path("isError").asBoolean()).as(rollback.body()).isFalse();
    assertThat(rollback.text()).contains("Rolled back");
  }

  @Test
  public void passesARefusalOfTheTokenOnWithItsChallenge() {
    String arguments = "{\"orderNumber\": \"" + UUID.randomUUID() + "\", \"content\": {\"item\": \"Tea\", \"quantity\": 1}}";
    Response withoutToken = call("PlaceOrder", arguments, null);
    assertThat(withoutToken.status()).isEqualTo(401);
    assertThat(withoutToken.headers().firstValue("WWW-Authenticate").orElseThrow()).startsWith("Bearer");
    assertThat(withoutToken.result().path("isError").asBoolean()).isTrue();

    Response withoutScope = call("PlaceOrder", arguments, "token-of-bob");
    assertThat(withoutScope.status()).isEqualTo(403);
    assertThat(withoutScope.headers().firstValue("WWW-Authenticate").orElseThrow()).contains("insufficient_scope").contains("orders");
  }

  @Test
  public void answersAnErrorOfTheApplicationAsAnErrorOfTheTool() {
    // Invalid content, as the application parses it
    Response response = call("PlaceOrder", "{\"orderNumber\": \"" + UUID.randomUUID() + "\", \"content\": {\"item\": \"Tea\", \"colour\": \"green\"}}", "token-of-ada");
    assertThat(response.status()).isEqualTo(200);
    assertThat(response.result().path("isError").asBoolean()).isTrue();
    assertThat(response.text()).startsWith("400\n").contains("Bad Request");
    assertThat(response.result().has("structuredContent")).isFalse();
  }

  @Test
  public void answersInvalidArgumentsAsAnErrorOfTheTool() {
    Response response = call("PlaceOrder", "{\"content\": {}}", "token-of-ada");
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
    // With a token, which the application verifies when a tool is called
    assertThat(rpc(protectedServer, "tools/list", "{}", "Authorization", "Bearer token-of-ada").status()).isEqualTo(200);
  }

  @Test
  public void pointsTheChallengesOfTheApplicationToTheMetadata() {
    String arguments = "{\"orderNumber\": \"" + UUID.randomUUID() + "\", \"content\": {\"item\": \"Tea\", \"quantity\": 1}}";
    Response invalid = call(protectedServer, "PlaceOrder", arguments, "nonsense");
    assertThat(invalid.status()).isEqualTo(401);
    assertThat(invalid.headers().firstValue("WWW-Authenticate").orElseThrow())
        .startsWith("Bearer resource_metadata=\"" + metadataUrl + "\", realm=\"orders\"")
        .contains("error=\"invalid_token\"");
    Response withoutScope = call(protectedServer, "PlaceOrder", arguments, "token-of-bob");
    assertThat(withoutScope.status()).isEqualTo(403);
    assertThat(withoutScope.headers().firstValue("WWW-Authenticate").orElseThrow())
        .startsWith("Bearer resource_metadata=\"" + metadataUrl + "\", ")
        .contains("error=\"insufficient_scope\"", "scope=\"orders\"");
    Response placed = call(protectedServer, "PlaceOrder", arguments, "token-of-ada");
    assertThat(placed.result().path("isError").asBoolean()).as(placed.body()).isFalse();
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
