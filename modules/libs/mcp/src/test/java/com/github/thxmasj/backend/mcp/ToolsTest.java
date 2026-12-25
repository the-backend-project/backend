package com.github.thxmasj.backend.mcp;

import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.HttpRequest.Method.DELETE;
import static com.github.thxmasj.backend.http.HttpRequest.Method.GET;
import static com.github.thxmasj.backend.http.HttpRequest.Method.POST;
import static com.github.thxmasj.backend.http.HttpRequest.Method.PUT;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.pathEntityId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.pathMessageId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.when;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest.Rollback;
import com.github.thxmasj.backend.mcp.Tools.Request;
import com.github.thxmasj.backend.mcp.Tools.Tool;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/// The tools made of the descriptions of inbox requests, and the requests their calls make
public class ToolsTest {

  private static final JsonMapper mapper = JsonMapper.builder().build();

  record Order(String item, int quantity) {}

  static final EventType<Order, Order> OrderPlaced = EventType.of("Order placed", UUID.randomUUID(), DataType.json(Order.class));
  static final EventType<Order, Order> OrderChanged = EventType.of("Order changed", UUID.randomUUID(), DataType.json(Order.class));
  static final EventType<Void, Void> OrderCancelled = EventType.of("Order cancelled", UUID.randomUUID());
  static final EntityType Orders = EntityType.of("Order", UUID.randomUUID(), Map::<State, List<TransitionModel<?, ?>>>of);

  static final HttpInboxRequest<Order> ChangeOrder = HttpInboxRequest.matching(PUT, "/orders/{orderId}/changes/{changeId}")
      .contentParser(HttpInbox.jsonParser(Order.class))
      .deduplicateOn(pathMessageId("changeId"))
      .process(when("quantity == 0", o -> o.quantity() == 0), OrderCancelled, Orders, pathEntityId("orderId"))
      .process(OrderChanged, Orders, r -> r.body(), pathEntityId("orderId"))
      .rollback(Rollback.matching(DELETE, "/orders/{orderId}/changes/{changeId}")
          .noContent()
          .deduplicateOn(pathMessageId("changeId")))
      .build("ChangeOrder", UUID.randomUUID());
  static final HttpInboxRequest<Void> GetOrder = HttpInboxRequest.matching(GET, "/orders/{orderId}")
      .noContent()
      .process(OrderCancelled, Orders, pathEntityId("orderId"))
      .build("Get order", UUID.randomUUID());
  static final HttpInboxRequest<Order> Undescribed = HttpInboxRequest.matching(POST, "/orders")
      .contentParser(m -> valid(new Order(new String(m.body()), 1)))
      .process(OrderPlaced, Orders, r -> r.body(), newEntity())
      .build("PlaceOrderAsText", UUID.randomUUID());
  static final HttpInboxRequest<Void> Predicate = HttpInboxRequest.matching(m -> m.method() == GET)
      .noContent()
      .process(OrderCancelled, Orders, newEntity())
      .build("Anything", UUID.randomUUID());

  // The message id is in a header, which a call couldn't give
  static final HttpInboxRequest<Order> PlaceOrder = HttpInboxRequest.matching(POST, "/orders")
      .contentParser(HttpInbox.jsonParser(Order.class))
      .deduplicateOn((r, _) -> valid(r.headerValue("Idempotency-Key")))
      .process(OrderPlaced, Orders, r -> r.body(), newEntity())
      .build("PlaceOrder", UUID.randomUUID());
  // The rollback is given the message id in a header, which a call couldn't give
  static final HttpInboxRequest<Order> AmendOrder = HttpInboxRequest.matching(PUT, "/orders/{orderId}/amendments/{amendmentId}")
      .contentParser(HttpInbox.jsonParser(Order.class))
      .deduplicateOn(pathMessageId("amendmentId"))
      .process(OrderChanged, Orders, r -> r.body(), pathEntityId("orderId"))
      .rollback(Rollback.matching(DELETE, "/orders/{orderId}/amendments")
          .noContent()
          .deduplicateOn((r, _) -> valid(r.headerValue("Amendment-Id"))))
      .build("AmendOrder", UUID.randomUUID());

  private static final Tools tools = Tools.of(List.of(ChangeOrder, GetOrder, Undescribed, Predicate, PlaceOrder, AmendOrder));

  @Test
  public void isAToolForEachRequestWithDescribedContentAndForItsRollback() {
    assertThat(tools.all()).extracting(Tool::name).containsExactly("ChangeOrder", "RollbackChangeOrder", "Get_order", "AmendOrder");
  }

  @Test
  public void describesWhatTheRequestDoes() {
    Tool tool = tools.named("ChangeOrder").orElseThrow();
    assertThat(tool.description()).isEqualTo(
        "Sends PUT /orders/{orderId}/changes/{changeId} to the application. It triggers Order cancelled on the Order"
            + " orderId when quantity == 0; otherwise Order changed on the Order orderId. The request is processed once"
            + " for each changeId: give a new unique value for a new request, and the same value again when retrying it,"
            + " e.g. after a timeout, so that it isn't processed twice. It can be rolled back with the tool"
            + " RollbackChangeOrder."
    );
    assertThat(mapper.readTree(mapper.writeValueAsString(tool.definition()))).isEqualTo(mapper.readTree("""
        {
          "name": "ChangeOrder",
          "description": "%s",
          "inputSchema": {
            "type": "object",
            "properties": {
              "orderId": {"type": "string", "minLength": 1, "description": "The id of the Order"},
              "changeId": {"type": "string", "minLength": 1, "description": "The message id of the request: a new unique value for a new request, the same when retrying it"},
              "content": {
                "type": "object",
                "properties": {"item": {"type": "string"}, "quantity": {"type": "integer"}},
                "additionalProperties": false,
                "description": "The JSON content of the request"
              }
            },
            "required": ["orderId", "changeId", "content"],
            "additionalProperties": false
          },
          "annotations": {"readOnlyHint": false, "idempotentHint": true}
        }
        """.formatted(tool.description())));
  }

  @Test
  public void describesTheRollback() {
    Tool tool = tools.named("RollbackChangeOrder").orElseThrow();
    assertThat(tool.description()).isEqualTo(
        "Rolls back a request of the tool ChangeOrder. Sends DELETE /orders/{orderId}/changes/{changeId} to the"
            + " application. Rolling back the same request again does nothing more."
    );
    assertThat(tool.inputSchema().path("required")).hasSize(2);
    assertThat(tool.inputSchema().path("properties").path("changeId").path("description").asString())
        .isEqualTo("The message id of the ChangeOrder request to roll back, as it was given to ChangeOrder");
  }

  @Test
  public void marksAGetReadOnly() {
    JsonNode definition = tools.named("Get_order").orElseThrow().definition();
    assertThat(definition.path("annotations").path("readOnlyHint").asBoolean()).isTrue();
    assertThat(definition.path("annotations").has("idempotentHint")).isFalse();
    assertThat(definition.path("inputSchema").path("properties").has("content")).isFalse();
  }

  @Test
  public void makesTheRequestOfACall() {
    Tool tool = tools.named("ChangeOrder").orElseThrow();
    Validated<Request> request = tool.request(mapper.readTree("""
        {"orderId": "a b/c+d", "changeId": 42, "content": {"item": "Tea", "quantity": 2}}
        """));
    assertThat(request).isEqualTo(valid(new Request(PUT, "/orders/a%20b%2Fc%2Bd/changes/42", "{\"item\":\"Tea\",\"quantity\":2}")));
    // The inbox request matches it, and decodes the path parameters as they were given
    assertThat(ChangeOrder.matches(new com.github.thxmasj.backend.http.HttpRequest<>(PUT, java.net.URI.create(request.validValue().path()), com.github.thxmasj.backend.http.Headers.none(), null))).isTrue();
    assertThat(tools.named("Get_order").orElseThrow().request(mapper.readTree("{\"orderId\": \"1\"}")))
        .isEqualTo(valid(new Request(GET, "/orders/1", null)));
  }

  @Test
  public void sendsTheSameContentInAnyOrderAsTheSameBody() {
    Tool tool = tools.named("ChangeOrder").orElseThrow();
    Request first = tool.request(mapper.readTree("""
        {"orderId": "1", "changeId": "2", "content": {"quantity": 2, "item": "Tea"}}
        """)).validValue();
    Request retry = tool.request(mapper.readTree("""
        {"content": {"item": "Tea", "quantity": 2}, "changeId": "2", "orderId": "1"}
        """)).validValue();
    assertThat(retry).isEqualTo(first);
  }

  @Test
  public void refusesInvalidArguments() {
    Tool tool = tools.named("ChangeOrder").orElseThrow();
    assertThat(tool.request(mapper.readTree("[]")).invalidReason()).isEqualTo("The arguments are not an object");
    assertThat(tool.request(mapper.readTree("{\"orderId\": \"1\", \"content\": {}}")).invalidReason()).isEqualTo("The argument changeId is required");
    assertThat(tool.request(mapper.readTree("{\"orderId\": \"\", \"changeId\": \"1\", \"content\": {}}")).invalidReason()).isEqualTo("The argument orderId is empty");
    assertThat(tool.request(mapper.readTree("{\"orderId\": {}, \"changeId\": \"1\", \"content\": {}}")).invalidReason()).isEqualTo("The argument orderId is not a string");
    assertThat(tool.request(mapper.readTree("{\"orderId\": \"1\", \"changeId\": \"1\"}")).invalidReason()).isEqualTo("The argument content is required");
    assertThat(tool.request(mapper.readTree("{\"orderId\": \"1\", \"changeId\": \"1\", \"content\": {}, \"dryRun\": true}")).invalidReason()).isEqualTo("The tool ChangeOrder takes no argument dryRun");
    assertThat(tool.request(null).invalidReason()).isEqualTo("The argument orderId is required");
    assertThat(tool.request(mapper.readTree("{\"orderId\": \"..\", \"changeId\": \"1\", \"content\": {}}")).invalidReason())
        .isEqualTo("The argument orderId is .., which a path can't have as a segment");
    assertThat(tool.request(mapper.readTree("{\"orderId\": \".\", \"changeId\": \"1\", \"content\": {}}")).invalidReason())
        .isEqualTo("The argument orderId is ., which a path can't have as a segment");
  }

  @Test
  public void namesTheScopesTheAccessTokenOfACallMustHave() {
    var cancelOrder = HttpInboxRequest.matching(PUT, "/orders/{orderId}/cancellation")
        .noContent()
        .deduplicateOn(pathMessageId("orderId"))
        .authorizer(HttpInbox.bearerToken(_ -> Optional.empty(), null, (_, t) -> Optional.of(t.subject()), "orders", "orders:cancel"))
        .process(OrderCancelled, Orders, pathEntityId("orderId"))
        .rollback(Rollback.matching(DELETE, "/orders/{orderId}/cancellation")
            .noContent()
            .deduplicateOn(pathMessageId("orderId"))
            .authorizer(HttpInbox.bearerToken(_ -> Optional.empty(), null, (_, t) -> Optional.of(t.subject()), "orders")))
        .build("CancelOrder", UUID.randomUUID());
    var lookUpOrder = HttpInboxRequest.matching(GET, "/orders/{orderId}/status")
        .noContent()
        .authorizer(HttpInbox.bearerToken(_ -> Optional.empty(), null, (_, t) -> Optional.of(t.subject())))
        .process(OrderCancelled, Orders, pathEntityId("orderId"))
        .build("LookUpOrder", UUID.randomUUID());
    var authorized = Tools.of(List.of(cancelOrder, lookUpOrder, GetOrder));

    assertThat(authorized.named("CancelOrder").orElseThrow().description())
        .endsWith(" It requires an access token with the scopes orders, orders:cancel.");
    assertThat(authorized.named("RollbackCancelOrder").orElseThrow().description())
        .endsWith(" It requires an access token with the scope orders.");
    assertThat(authorized.named("LookUpOrder").orElseThrow().description()).endsWith(" It requires an access token.");
    assertThat(authorized.named("Get_order").orElseThrow().description()).doesNotContain("access token");
    assertThat(authorized.named("LookUpOrder").orElseThrow().requiresAccessToken()).isTrue();
    assertThat(authorized.named("RollbackCancelOrder").orElseThrow().requiresAccessToken()).isTrue();
    assertThat(authorized.named("Get_order").orElseThrow().requiresAccessToken()).isFalse();
    assertThat(authorized.scopes()).containsExactly("orders", "orders:cancel");
    assertThat(tools.scopes()).isEmpty();
  }

  @Test
  public void refusesTwoToolsOfTheSameName() {
    assertThatThrownBy(() -> Tools.of(List.of(GetOrder, GetOrder)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Two tools are named Get_order");
  }

}
