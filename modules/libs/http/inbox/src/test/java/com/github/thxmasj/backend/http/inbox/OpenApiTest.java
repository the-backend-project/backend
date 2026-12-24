package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.http.HttpRequest.Method.DELETE;
import static com.github.thxmasj.backend.http.HttpRequest.Method.GET;
import static com.github.thxmasj.backend.http.HttpRequest.Method.POST;
import static com.github.thxmasj.backend.http.HttpRequest.Method.PUT;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.pathEntityId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.pathMessageId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.when;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequestDescriptionTest.OrderCancelled;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequestDescriptionTest.OrderChanged;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequestDescriptionTest.OrderPlaced;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequestDescriptionTest.Orders;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest.Rollback;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequestDescriptionTest.Order;
import com.github.thxmasj.backend.http.inbox.HttpServer.Listening;
import com.github.thxmasj.backend.http.outbox.NettyHttpClient;
import com.github.thxmasj.backend.http.outbox.NettyHttpClientBuilder;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/// The OpenAPI description an inbox serves of its requests
public class OpenApiTest {

  private static final JsonMapper mapper = JsonMapper.builder().build();

  static final HttpInboxRequest<Order> PlaceOrder = HttpInboxRequest.matching(POST, "/orders")
      .contentParser(HttpInbox.jsonParser(Order.class))
      .process(OrderPlaced, Orders, r -> r.body(), newEntity())
      .build("PlaceOrder", UUID.fromString("7d2e4b1a-6c3f-4e58-9a07-1b5d8f2c3e01"));

  static final HttpInboxRequest<Order> ChangeOrder = HttpInboxRequest.matching(PUT, "/orders/{orderId}/changes/{changeId}")
      .contentParser(HttpInbox.jsonParser(Order.class))
      .deduplicateOn(pathMessageId("changeId"))
      .process(when("quantity == 0", o -> o.quantity() == 0), OrderCancelled, Orders, pathEntityId("orderId"))
      .process(OrderChanged, Orders, r -> r.body(), pathEntityId("orderId"))
      .rollback(Rollback.matching(DELETE, "/orders/{orderId}/changes/{changeId}")
          .noContent()
          .deduplicateOn(pathMessageId("changeId")))
      .build("ChangeOrder", UUID.fromString("7d2e4b1a-6c3f-4e58-9a07-1b5d8f2c3e02"));

  /// A request matched by a predicate, which has no description
  static final HttpInboxRequest<Void> CancelOrders = HttpInboxRequest.matching(r -> r.requestLine().startsWith("DELETE /orders"))
      .noContent()
      .process(OrderCancelled, Orders, newEntity())
      .build("CancelOrders", UUID.fromString("7d2e4b1a-6c3f-4e58-9a07-1b5d8f2c3e03"));

  /// A request whose content is parsed by a function, which doesn't say what it takes
  static final HttpInboxRequest<byte[]> ImportOrders = HttpInboxRequest.matching(POST, "/imports")
      .contentParser(r -> Validated.valid(r.body()))
      .process(OrderCancelled, Orders, newEntity())
      .build("ImportOrders", UUID.fromString("7d2e4b1a-6c3f-4e58-9a07-1b5d8f2c3e04"));

  /// A request with the method and path of one before it, which takes its requests
  static final HttpInboxRequest<Void> PlaceOrderAgain = HttpInboxRequest.matching(POST, "/orders")
      .noContent()
      .process(OrderCancelled, Orders, newEntity())
      .build("PlaceOrderAgain", UUID.fromString("7d2e4b1a-6c3f-4e58-9a07-1b5d8f2c3e05"));

  @Test
  public void describesTheRequestsWithADescription() {
    String description = OpenApi.description(List.of(PlaceOrder, ChangeOrder, CancelOrders, ImportOrders, PlaceOrderAgain), "/openapi.json", "Orders");

    var document = (ObjectNode) mapper.readTree(description);
    // Made of the paths, which the test of the version shows
    assertThat(document.path("info").path("version").asString()).matches("[0-9a-f]{8}");
    document.withObject("info").remove("version");
    assertThat(document).isEqualTo(mapper.readTree("""
        {
          "openapi": "3.1.0",
          "info": {"title": "Orders"},
          "paths": {
            "/orders": {
              "post": {
                "operationId": "PlaceOrder",
                "description": "Triggers Order placed on a new Order.",
                "requestBody": {
                  "required": true,
                  "content": {"application/json": {"schema": {
                    "type": "object",
                    "properties": {"item": {"type": "string"}, "quantity": {"type": "integer"}},
                    "additionalProperties": false
                  }}}
                },
                "responses": {"default": {"description": "The response of the application"}}
              }
            },
            "/orders/{orderId}/changes/{changeId}": {
              "put": {
                "operationId": "ChangeOrder",
                "description": "Triggers Order cancelled on the Order orderId when quantity == 0; otherwise Order changed on the Order orderId. The request is processed once for each changeId: a request with the message id of an earlier one gets the response of the first, so that a retry, e.g. after a timeout, isn't processed twice. It can be rolled back with RollbackChangeOrder.",
                "parameters": [
                  {"name": "orderId", "in": "path", "required": true, "description": "The id of the Order", "schema": {"type": "string", "minLength": 1}},
                  {"name": "changeId", "in": "path", "required": true, "description": "The message id of the request: a new unique value for a new request, the same when retrying it", "schema": {"type": "string", "minLength": 1}}
                ],
                "requestBody": {
                  "required": true,
                  "content": {"application/json": {"schema": {
                    "type": "object",
                    "properties": {"item": {"type": "string"}, "quantity": {"type": "integer"}},
                    "additionalProperties": false
                  }}}
                },
                "responses": {"default": {"description": "The response of the application"}}
              },
              "delete": {
                "operationId": "RollbackChangeOrder",
                "description": "Rolls back a request of ChangeOrder. Rolling back the same request again does nothing more.",
                "parameters": [
                  {"name": "orderId", "in": "path", "required": true, "description": "The parameter orderId of the path", "schema": {"type": "string", "minLength": 1}},
                  {"name": "changeId", "in": "path", "required": true, "description": "The message id of the ChangeOrder request to roll back", "schema": {"type": "string", "minLength": 1}}
                ],
                "responses": {"default": {"description": "The response of the application"}}
              }
            },
            "/imports": {
              "post": {
                "operationId": "ImportOrders",
                "description": "Triggers Order cancelled on a new Order.",
                "requestBody": {
                  "description": "The content of the request, which its description doesn't give",
                  "content": {"*/*": {}}
                },
                "responses": {"default": {"description": "The response of the application"}}
              }
            }
          }
        }
        """));
  }

  private static HttpInboxRequest<Void> request(String name, HttpRequest.Method method, String pathTemplate, String parameter) {
    var builder = HttpInboxRequest.matching(method, pathTemplate).noContent();
    return (parameter == null
        ? builder.process(OrderCancelled, Orders, newEntity())
        : builder.process(OrderCancelled, Orders, pathEntityId(parameter))
    ).build(name, UUID.randomUUID());
  }

  @Test
  public void makesTheVersionOfThePaths() {
    String version = version(List.of(PlaceOrder, ChangeOrder), "Orders");

    assertThat(version(List.of(PlaceOrder, ChangeOrder), "Orders")).isEqualTo(version);
    assertThat(version(List.of(PlaceOrder, ChangeOrder), "Other title")).isEqualTo(version);
    assertThat(version(List.of(PlaceOrder), "Orders")).isNotEqualTo(version);
    assertThat(version(List.of(PlaceOrder, ChangeOrder, request("GetOrder", GET, "/orders/{id}", "id")), "Orders")).isNotEqualTo(version);
    // Not in the description, as it is matched by a predicate
    assertThat(version(List.of(PlaceOrder, ChangeOrder, CancelOrders), "Orders")).isEqualTo(version);
  }

  @Test
  public void makesTheVersionOfThePathsWhateverTheOrderOfThePropertiesAndOfTheRequiredOnes() {
    // As Jackson may find the properties of a content type in another order in another run
    String version = OpenApi.documentVersion(paths("""
        {"properties": {"item": {"type": "string"}, "quantity": {"type": "integer"}}, "required": ["item", "quantity"]}"""));

    assertThat(OpenApi.documentVersion(paths("""
        {"required": ["quantity", "item"], "properties": {"quantity": {"type": "integer"}, "item": {"type": "string"}}}""")))
        .isEqualTo(version);
    assertThat(OpenApi.documentVersion(paths("""
        {"properties": {"item": {"type": "string"}, "quantity": {"type": "integer"}}, "required": ["item"]}""")))
        .isNotEqualTo(version);
  }

  private static ObjectNode paths(String schema) {
    return (ObjectNode) mapper.readTree("""
        {"/orders": {"post": {"requestBody": {"required": true, "content": {"application/json": {"schema": %s}}}}}}
        """.formatted(schema));
  }

  private static String version(List<HttpInboxRequest<?>> requests, String title) {
    return mapper.readTree(OpenApi.description(requests, "/openapi.json", title)).path("info").path("version").asString();
  }

  @Test
  public void leavesOutARequestWhichAPathBeforeItTakesAllTheRequestsOfAndSpellsAPathOfTheSameShapeAsTheOneBeforeIt() {
    String description = OpenApi.description(List.of(
        request("GetOrder", GET, "/orders/{id}", "id"),
        // Routed to GetOrder, every one of them
        request("GetOrderAgain", GET, "/orders/{orderId}", "orderId"),
        request("GetNewOrder", GET, "/orders/new", null),
        // Of the same shape as GetOrder's path, which OpenAPI doesn't allow two spellings of
        request("CancelOrder", DELETE, "/orders/{orderId}", "orderId"),
        // Only some of whose requests GetItem's path takes, so both are in it
        request("GetNewItem", GET, "/items/new", null),
        request("GetItem", GET, "/items/{id}", "id")
    ), "/openapi.json", "Orders");

    JsonNode paths = mapper.readTree(description).path("paths");
    assertThat(paths.propertyNames()).containsExactly("/orders/{id}", "/items/new", "/items/{id}");
    assertThat(paths.path("/orders/{id}").propertyNames()).containsExactly("get", "delete");
    assertThat(paths.path("/orders/{id}").path("get").path("operationId").asString()).isEqualTo("GetOrder");
    JsonNode cancel = paths.path("/orders/{id}").path("delete");
    assertThat(cancel.path("operationId").asString()).isEqualTo("CancelOrder");
    assertThat(cancel.path("parameters").path(0).path("name").asString()).isEqualTo("id");
    assertThat(cancel.path("parameters").path(0).path("description").asString()).isEqualTo("The id of the Order");
    assertThat(cancel.path("description").asString()).isEqualTo("Triggers Order cancelled on the Order id.");
    assertThat(paths.path("/items/new").path("get").path("operationId").asString()).isEqualTo("GetNewItem");
    assertThat(paths.path("/items/{id}").path("get").path("operationId").asString()).isEqualTo("GetItem");
  }

  @Test
  public void leavesOutTheRollbackOfARequestLeftOutAndDoesNotReferToARollbackLeftOut() {
    var rollbackCovered = HttpInboxRequest.matching(PUT, "/orders/{orderId}")
        .noContent()
        .deduplicateOn(pathMessageId("orderId"))
        .process(OrderCancelled, Orders, newEntity())
        .rollback(Rollback.matching(DELETE, "/orders/{orderId}").noContent().deduplicateOn(pathMessageId("orderId")))
        .build("PutOrder", UUID.randomUUID());
    var covered = HttpInboxRequest.matching(PUT, "/items/{itemId}")
        .noContent()
        .deduplicateOn(pathMessageId("itemId"))
        .process(OrderCancelled, Orders, newEntity())
        .rollback(Rollback.matching(DELETE, "/item-reversals/{itemId}").noContent().deduplicateOn(pathMessageId("itemId")))
        .build("PutItem", UUID.randomUUID());
    String description = OpenApi.description(List.of(
        request("DeleteOrder", DELETE, "/orders/{id}", "id"),
        rollbackCovered,
        request("PutAnyItem", PUT, "/items/{id}", null),
        covered
    ), "/openapi.json", "Orders");

    JsonNode paths = mapper.readTree(description).path("paths");
    assertThat(paths.path("/orders/{id}").propertyNames()).containsExactly("delete", "put");
    assertThat(paths.path("/orders/{id}").path("delete").path("operationId").asString()).isEqualTo("DeleteOrder");
    assertThat(paths.path("/orders/{id}").path("put").path("description").asString()).doesNotContain("RollbackPutOrder");
    // PutItem is left out, as PutAnyItem takes its requests, so its rollback is too
    assertThat(paths.propertyNames()).containsExactly("/orders/{id}", "/items/{id}");
    assertThat(description).doesNotContain("PutItem");
  }

  @Test
  public void takesIntoAccountTheRollbackOfARequestLeftOut() {
    var leftOut = HttpInboxRequest.matching(POST, "/orders/{orderId}")
        .noContent()
        .deduplicateOn(pathMessageId("orderId"))
        .process(OrderCancelled, Orders, newEntity())
        .rollback(Rollback.matching(DELETE, "/orders/{orderId}").noContent().deduplicateOn(pathMessageId("orderId")))
        .build("PostOrderAgain", UUID.randomUUID());
    String description = OpenApi.description(List.of(
        request("PostOrder", POST, "/orders/{id}", null),
        leftOut,
        // Its rollback takes the requests of this one
        request("DeleteOrder", DELETE, "/orders/{x}", null)
    ), "/openapi.json", "Orders");

    assertThat(mapper.readTree(description).path("paths").path("/orders/{id}").propertyNames()).containsExactly("post");
    assertThat(description).doesNotContain("DeleteOrder").doesNotContain("PostOrderAgain");
  }

  @Test
  public void describesAPathWithAnEmptySegmentAfterAParameterWhichDoesNotMatchIt() {
    String description = OpenApi.description(List.of(
        request("GetOrder", GET, "/orders/{id}", null),
        request("ListOrders", GET, "/orders/", null)
    ), "/openapi.json", "Orders");

    assertThat(mapper.readTree(description).path("paths").propertyNames()).containsExactly("/orders/{id}", "/orders/");
  }

  @Test
  public void takesIntoAccountARequestWithoutADescriptionMatchedByAPathTemplate() {
    var undescribed = HttpInboxRequest.matching(POST, "/orders")
        .noContent()
        .deduplicateOn((_, _) -> Validated.valid("1"))
        .process(OrderCancelled, Orders, newEntity())
        .rollback(Rollback.matching(r -> r.requestLine().startsWith("DELETE /orders")).noContent().deduplicateOn((_, _) -> Validated.valid("1")))
        .build("Undescribed", UUID.randomUUID());
    assertThat(undescribed.description()).isEmpty();

    String description = OpenApi.description(List.of(undescribed, PlaceOrder), "/openapi.json", "Orders");

    assertThat(mapper.readTree(description).path("paths").propertyNames()).isEmpty();
  }

  @Test
  public void leavesOutARequestOfThePathOfTheDescription() {
    String description = OpenApi.description(List.of(
        request("Spec", GET, "/openapi.json", null),
        request("PostSpec", POST, "/openapi.json", null)
    ), "/openapi.json", "Orders");

    JsonNode paths = mapper.readTree(description).path("paths");
    assertThat(paths.path("/openapi.json").propertyNames()).containsExactly("post");
    assertThat(description).doesNotContain("\"Spec\"");
  }

  @Test
  public void refusesARequestWhichThePathOfTheDescriptionTakesAllTheRequestsOf() {
    // Which the MCP server would otherwise make a tool of, though it would never be routed to
    assertThatThrownBy(() -> HttpInbox.of(List.of(request("Spec", GET, "/openapi.json", null))).openApi("/openapi.json", "Orders"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The OpenAPI description at /openapi.json takes the requests of Spec (GET /openapi.json)");
    assertThatThrownBy(() -> HttpInbox.of(List.of(request("GetFile", GET, "/files/{name}", "name"))).openApi("/files/{file}", "Orders"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The OpenAPI description at /files/{file} takes the requests of GetFile (GET /files/{name})");
    // Only some of whose requests, or of another method, it takes
    HttpInbox.of(List.of(
        request("GetFile", GET, "/files/{name}", "name"),
        request("PostSpec", POST, "/files/openapi.json", null)
    )).openApi("/files/openapi.json", "Orders");
  }

  @Test
  public void refusesTwoOperationsWithTheSameId() {
    var rollbackNamed = request("RollbackChangeOrder", POST, "/order-reversals", null);
    assertThatThrownBy(() -> HttpInbox.of(List.of(ChangeOrder, rollbackNamed)).openApi("/openapi.json", "Orders"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Two operations of the OpenAPI description are named RollbackChangeOrder");
  }

  /// Two properties of the same name, which Jackson can't make a deserializer of
  record Conflicting(@JsonProperty("a") String x, @JsonProperty("a") String y) {}

  @Test
  public void makesTheDescriptionWhenItIsFirstRequested() throws Exception {
    var conflicting = HttpInboxRequest.matching(POST, "/conflicts")
        .contentParser(HttpInbox.jsonParser(Conflicting.class))
        .notStored()
        .process(HttpInboxWithoutDatabaseTest.ArticleRequested, HttpInboxWithoutDatabaseTest.Article, newEntity())
        .build("PostConflict", UUID.randomUUID());
    assertThatThrownBy(() -> OpenApi.description(List.of(conflicting), "/openapi.json", "Orders"))
        .isInstanceOf(RuntimeException.class);
    // The inbox, e.g. a constant, is created all the same, as the description is made when it is first requested
    var inbox = HttpInbox.of(List.of(conflicting, HttpInboxWithoutDatabaseTest.ArticleRequest)).openApi("/openapi.json", "Orders");
    try (var stateMachine = StateMachine.builder(inbox.entityTypes()).build()) {
      Listening listener = new NettyHttpServer(stateMachine, inbox).listen(0);
      try {
        assertThat(get(listener, "/openapi.json").statusCode()).isEqualTo(500);
        // The other requests are answered
        assertThat(get(listener, "/articles/hello").statusCode()).isEqualTo(201);
      } finally {
        listener.close();
      }
    }
  }

  @Test
  public void servesTheDescriptionWithoutADatabase() throws Exception {
    var described = HttpInboxRequest.matching(GET, "/articles/{articleId}")
        .noContent()
        .notStored()
        .process(HttpInboxWithoutDatabaseTest.ArticleRequested, HttpInboxWithoutDatabaseTest.Article, newEntity())
        .build("GetArticle", UUID.fromString("7d2e4b1a-6c3f-4e58-9a07-1b5d8f2c3e06"));
    var inbox = HttpInbox.of(List.of(described, HttpInboxWithoutDatabaseTest.ArticleRequest)).openApi("/openapi.json", "Articles");
    try (var stateMachine = StateMachine.builder(inbox.entityTypes()).build()) {
      Listening listener = new NettyHttpServer(stateMachine, inbox).listen(0);
      try {
        HttpResponse<byte[]> response = get(listener, "/openapi.json");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        JsonNode description = mapper.readTree(new String(response.body(), StandardCharsets.UTF_8));
        assertThat(description.path("info").path("title").asString()).isEqualTo("Articles");
        assertThat(description.path("paths").propertyNames()).containsExactly("/articles/{articleId}");
        assertThat(description.path("paths").path("/articles/{articleId}").path("get").path("operationId").asString()).isEqualTo("GetArticle");
        // The other requests are routed as before
        assertThat(get(listener, "/articles/hello").statusCode()).isEqualTo(201);
      } finally {
        listener.close();
      }
    }
  }

  @Test
  public void servesOneDescription() {
    var inbox = HttpInbox.of(List.of(PlaceOrder)).openApi("/openapi.json", "Orders");
    assertThat(inbox.requests()).extracting(HttpInboxRequest::name).containsExactly("OpenApiRequest", "PlaceOrder");
    // Not a request of the API, so neither in the description nor a tool of an MCP server
    assertThat(inbox.requests().getFirst().description()).isEmpty();
    assertThatThrownBy(() -> inbox.openApi("/other.json", "Orders"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The inbox already serves an OpenAPI description");
    assertThatThrownBy(() -> HttpInbox.of(List.of(PlaceOrder)).openApi("openapi.json", "Orders"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static HttpResponse<byte[]> get(Listening listener, String path) {
    return new NettyHttpClient(new NettyHttpClientBuilder().build())
        .exchange(new HttpRequest<>(GET, URI.create("http://localhost:" + listener.port() + path), Headers.of(), null), Duration.ofSeconds(5))
        .block(Duration.ofSeconds(5));
  }

}
