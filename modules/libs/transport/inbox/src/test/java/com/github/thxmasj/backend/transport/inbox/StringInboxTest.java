package com.github.thxmasj.backend.transport.inbox;

import static com.github.thxmasj.backend.core.EntitySelector.CreationMode.NeverCreate;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.newEntity;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EntityTypeGroup;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.core.EventTrigger;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.core.test.Init;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

/// An inbox whose messages and replies are plain strings, which shows that the inbox runs with any transport. As the
/// messages and replies are of the same data type, a reply is found by its event type, not its data type, which the
/// accepted request has too.
///
/// A message is `reply:<id>`, whose order the application places and replies to, or `silent:<id>`, whose order it holds
/// without replying. The message is its own message id. A reply is the kind of reply and its detail, e.g.
/// `Accepted:Placed`. A message is rolled back with `undo:<message>`. A message `once:<credential>:<id>` of a third
/// inbox is authorized by a credential which may be used once, and deduplicated by the id, and rolled back with
/// `onceundo:<credential>:<id>`, authorized the same way.
public class StringInboxTest {

  private enum OrderState implements State {Placed, Held}

  private static final InboxEventTypes<String, String, String> EVENT_TYPES =
      InboxEventTypes.of(DataType.string(), DataType.string(), DataType.string());

  private static final Replies<String, String> REPLIES = new Replies<>() {
    @Override
    public String reply(Kind kind, String detail, EventReference reference, String correlationId, ZonedDateTime timestamp) {
      return kind + ":" + detail;
    }

    @Override
    public String refused(String refusal, String correlationId, ZonedDateTime timestamp) {
      return "Refused:" + refusal;
    }
  };

  private static final InboxTransport<String, String, String> TRANSPORT =
      new InboxTransport<>(EVENT_TYPES, REPLIES, "String message", "Add it to the replies of the request");

  private static final EventType<String, String> OrderPlaced =
      EventType.of("Order placed", UUID.fromString("0b0f3c1e-5d0a-4c55-9a43-1f6b1a2c7e01"), DataType.string());
  private static final EventType<String, String> OrderHeld =
      EventType.of("Order held", UUID.fromString("0b0f3c1e-5d0a-4c55-9a43-1f6b1a2c7e02"), DataType.string());

  /// The inbox request of the orders, whose transitions are made of its definition
  private static final class OrderRequest implements InboxRequest {

    private final String name;
    private final UUID id;
    private final EntityType orders;
    /// Whether the requests are `once:` messages, authorized by a credential which may be used once
    private final boolean once;
    private Map<State, List<TransitionModel<?, ?>>> transitions;

    private OrderRequest(String name, UUID id, EntityType orders) {
      this(name, id, orders, false);
    }

    private OrderRequest(String name, UUID id, EntityType orders, boolean once) {
      this.name = name;
      this.id = id;
      this.orders = orders;
      this.once = once;
    }

    RequestDefinition<String, String, String, String> definition() {
      if (once)
        return new RequestDefinition<>(
            this,
            m -> m.startsWith("once:"),
            new Checks<>(
                Validated::valid,
                // The order is its message id, so a retry with another credential gets the first reply
                (message, _) -> Validated.valid(message.split(":")[2]),
                onceAuthorizer,
                List.of(new Route<>(null, StringInboxTest::newOrder))
            ),
            List.of(new InboxProcess<>(null, OrderPlaced, orders, RoutedRequest::body)),
            // A retry is compared without its credential, as a transport masks credentials, e.g. HTTP the DPoP header
            m -> "once:" + m.split(":")[2],
            List.of(),
            // A rollback onceundo:<credential>:<id> is authorized once too
            new InboxRollback<>(
                m -> m.startsWith("onceundo:"),
                new Checks<>(Validated::valid, (message, _) -> Validated.valid(message.split(":")[2]), onceAuthorizer, null),
                m -> "onceundo:" + m.split(":")[2]
            ),
            UnaryOperator.identity(),
            UnaryOperator.identity(),
            _ -> false
        );
      return new RequestDefinition<>(
          this,
          m -> m.startsWith("reply:") || m.startsWith("silent:"),
          new Checks<>(
              Validated::valid,
              (message, _) -> Validated.valid(message),
              null,
              List.of(new Route<>(m -> m.startsWith("reply:"), StringInboxTest::newOrder), new Route<>(null, StringInboxTest::newOrder))
          ),
          List.of(
              new InboxProcess<>("reply", OrderPlaced, orders, RoutedRequest::body),
              new InboxProcess<>(null, OrderHeld, orders, RoutedRequest::body)
          ),
          UnaryOperator.identity(),
          List.of(),
          new InboxRollback<>(
              m -> m.startsWith("undo:"),
              new Checks<>(Validated::valid, (message, _) -> Validated.valid(message.substring("undo:".length())), null, null),
              UnaryOperator.identity()
          ),
          UnaryOperator.identity(),
          UnaryOperator.identity(),
          _ -> false
      );
    }

    @Override
    public String name() {
      return name;
    }

    @Override
    public UUID id() {
      return id;
    }

    @Override
    public synchronized Map<State, List<TransitionModel<?, ?>>> transitions() {
      if (transitions == null)
        transitions = InboxTransitions.of(definition(), TRANSPORT);
      return transitions;
    }
  }

  /// Authorizes a `once:` or `onceundo:` message by its credential, which may be used once
  /// How often each message with an expiring credential has been checked
  private static final Map<String, Integer> checks = new java.util.concurrent.ConcurrentHashMap<>();

  /// A credential `expiring<n>-<id>` is refused once it has been checked more than n times, as a DPoP proof is when it
  /// gets too old between two checks
  private static final Authorizer<String, String, String> onceAuthorizer = Authorizer.once((message, _) -> {
    String credential = message.split(":")[1];
    if (credential.startsWith("expiring") && checks.merge(message, 1, Integer::sum) > Integer.parseInt(credential.substring("expiring".length(), credential.indexOf('-'))))
      return Authorization.refused("Expired " + credential);
    return Authorization.authorizedOnce("alice", credential, "Reused " + credential);
  });

  private static Validated<EntitySelector> newOrder(String message, String body) {
    return Validated.valid(newEntity());
  }

  /// The order requests of both inboxes, which the orders reply to
  private static final EntityTypeGroup OrderRequests = EntityTypeGroup.of(
      "OrderRequests",
      UUID.fromString("0b0f3c1e-5d0a-4c55-9a43-1f6b1a2c7e20"),
      entityType -> entityType instanceof OrderRequest
  );

  private final OrderRequest request;
  private final InboxRouting<String, String, String> routing;
  private final InboxRouting<String, String, String> otherRouting;
  private final InboxRouting<String, String, String> onceRouting;
  private final StateMachine machine;

  /// Two inboxes of the transport in one state machine, each with a routing of its own
  public StringInboxTest() {
    EntityType orders = EntityType.of("Orders", UUID.randomUUID(), () -> Map.of(
        Begin, List.of(
            onEvent(OrderPlaced).to(OrderState.Placed)
                .assemble(c -> tuple(c.input(), c.eventReference()))
                .trigger(EVENT_TYPES.requestCompleted()).with(d -> tuple("Placed", d.t2())).on(OrderRequests).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t1()),
            onEvent(OrderHeld).to(OrderState.Held).assembleInput().output(d -> d)
        ),
        OrderState.Placed, List.of(),
        OrderState.Held, List.of()
    ));
    request = new OrderRequest("OrderRequest", UUID.fromString("0b0f3c1e-5d0a-4c55-9a43-1f6b1a2c7e10"), orders);
    var otherRequest = new OrderRequest("OtherOrderRequest", UUID.fromString("0b0f3c1e-5d0a-4c55-9a43-1f6b1a2c7e11"), orders);
    routing = new InboxRouting<>("StringRouting", UUID.fromString("0b0f3c1e-5d0a-4c55-9a43-1f6b1a2c7e30"), List.of(request.definition()), TRANSPORT);
    otherRouting = new InboxRouting<>("OtherStringRouting", UUID.fromString("0b0f3c1e-5d0a-4c55-9a43-1f6b1a2c7e31"), List.of(otherRequest.definition()), TRANSPORT);
    var onceRequest = new OrderRequest("OnceOrderRequest", UUID.fromString("0b0f3c1e-5d0a-4c55-9a43-1f6b1a2c7e12"), orders, true);
    onceRouting = new InboxRouting<>("OnceStringRouting", UUID.fromString("0b0f3c1e-5d0a-4c55-9a43-1f6b1a2c7e32"), List.of(onceRequest.definition()), TRANSPORT);
    routing.checkReplies();
    otherRouting.checkReplies();
    onceRouting.checkReplies();
    machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(
            routing,
            otherRouting,
            onceRouting,
            request,
            otherRequest,
            onceRequest,
            InboxMessageIds.MessageIds,
            InboxIndex.Index,
            orders
        )
    );
  }

  /// The reply to a message, or null if none came within the timeout
  private String receive(String message, Duration timeout) {
    return receive(routing, message, timeout);
  }

  /// The reply to a message received by the inbox of the routing, or null if none came within the timeout
  private String receive(InboxRouting<String, String, String> routing, String message, Duration timeout) {
    return machine.onEvent(trigger(routing), message, timeout)
        // The first event is the message received, and the second the reply
        .skip(1)
        .next()
        .map(Event::getUnmarshalledData)
        .map(String.class::cast)
        .timeout(timeout)
        .onErrorResume(_ -> Mono.empty())
        .block(timeout.plusSeconds(5));
  }

  private static EventTrigger.Immediate<String, String, ?> trigger(InboxRouting<String, String, String> routing) {
    return EventTrigger.trigger(EVENT_TYPES.requestReceived(), routing).withCorrelationId(UUID.randomUUID().toString());
  }

  /// Sends a message the application doesn't reply to. Its processing isn't cancelled while it is stored, which waiting
  /// for a reply with a timeout would do on a slow machine, until the returned subscription is disposed.
  private Disposable send(String message) {
    return machine.onEvent(trigger(routing), message, Duration.ofSeconds(10)).subscribe(_ -> {}, _ -> {});
  }

  /// The state of the request of a message once it is stored, which is found by its message id, as a rollback finds it
  private State awaitStored(String message) {
    var selector = EntitySelector.idEvent(InboxMessageIds.MessageIdClaimed, new MessageId("N/A", message), NeverCreate);
    return Mono.defer(() -> machine.onStatus(selector, request).onErrorResume(_ -> Mono.empty()))
        .repeatWhenEmpty(repeats -> repeats.delayElements(Duration.ofMillis(100)))
        .block(Duration.ofSeconds(10));
  }

  @Test
  public void repeatedMessageGetsTheFirstReply() {
    String message = "reply:" + UUID.randomUUID();
    assertThat(receive(message, Duration.ofSeconds(10))).isEqualTo("Accepted:Placed");
    assertThat(receive(message, Duration.ofSeconds(10))).isEqualTo("Accepted:Placed");
  }

  /// The accepted request, of the same data type as the replies, isn't taken for a reply, so a message repeated while
  /// the first is still dispatched isn't answered with the first message
  @Test
  public void messageRepeatedBeforeTheFirstIsRepliedToIsNoRepeat() {
    String message = "silent:" + UUID.randomUUID();
    var first = send(message);
    assertThat(awaitStored(message)).isEqualTo(InboxState.Dispatched);
    assertThat(receive(message, Duration.ofSeconds(10))).isEqualTo("Invalid:Conflict");
    first.dispose();
  }

  /// A request still dispatched, which the application hasn't replied to, can be rolled back
  @Test
  public void dispatchedRequestIsRolledBack() {
    String message = "silent:" + UUID.randomUUID();
    var first = send(message);
    assertThat(awaitStored(message)).isEqualTo(InboxState.Dispatched);
    assertThat(receive("undo:" + message, Duration.ofSeconds(10))).isEqualTo("Accepted:Rolled back");
    first.dispose();
  }

  @Test
  public void eachInboxRepliesToItsOwnMessages() {
    assertThat(receive(routing, "reply:" + UUID.randomUUID(), Duration.ofSeconds(10))).isEqualTo("Accepted:Placed");
    assertThat(receive(otherRouting, "reply:" + UUID.randomUUID(), Duration.ofSeconds(10))).isEqualTo("Accepted:Placed");
  }

  /// A credential which may be used once is refused the second time, with the refusal of its authorizer, also for
  /// another message, while another credential is accepted
  @Test
  public void credentialUsedOnceIsRefusedTheSecondTime() {
    String credential = UUID.randomUUID().toString();
    assertThat(receive(onceRouting, "once:" + credential + ":" + UUID.randomUUID(), Duration.ofSeconds(10))).isEqualTo("Accepted:Placed");
    assertThat(receive(onceRouting, "once:" + credential + ":" + UUID.randomUUID(), Duration.ofSeconds(10))).isEqualTo("Refused:Reused " + credential);
    assertThat(receive(onceRouting, "once:" + UUID.randomUUID() + ":" + UUID.randomUUID(), Duration.ofSeconds(10))).isEqualTo("Accepted:Placed");
  }

  /// A rollback claims the credential it is authorized by, as a request does: it is refused when replayed, also with
  /// the credential of the request, while a retry with another credential gets the reply of the first rollback
  @Test
  public void rollbackAuthorizedOnceIsRefusedWhenReplayed() {
    String order = UUID.randomUUID().toString();
    String requestCredential = UUID.randomUUID().toString();
    String rollbackCredential = UUID.randomUUID().toString();
    assertThat(receive(onceRouting, "once:" + requestCredential + ":" + order, Duration.ofSeconds(10))).isEqualTo("Accepted:Placed");
    assertThat(receive(onceRouting, "onceundo:" + requestCredential + ":" + order, Duration.ofSeconds(10))).isEqualTo("Refused:Reused " + requestCredential);

    assertThat(receive(onceRouting, "onceundo:" + rollbackCredential + ":" + order, Duration.ofSeconds(10))).isEqualTo("Accepted:Rolled back");

    assertThat(receive(onceRouting, "onceundo:" + rollbackCredential + ":" + order, Duration.ofSeconds(10))).isEqualTo("Refused:Reused " + rollbackCredential);
    assertThat(receive(onceRouting, "onceundo:" + UUID.randomUUID() + ":" + order, Duration.ofSeconds(10))).isEqualTo("Accepted:Rolled back");
  }

  /// A rollback is checked by its authorizer when it is routed, and once more by the entity of the request it rolls
  /// back. One refused by then, e.g. as its DPoP proof has expired since it was routed, is answered with the refusal,
  /// and the request stays as it was, so it can be rolled back with a new credential.
  @Test
  public void rollbackRefusedByTheEntityOfTheRequestDoesNotRollBack() {
    // A rollback which is never refused, to count the checks of a rollback
    String counted = UUID.randomUUID().toString();
    assertThat(receive(onceRouting, "once:" + UUID.randomUUID() + ":" + counted, Duration.ofSeconds(10))).isEqualTo("Accepted:Placed");
    String countedRollback = "onceundo:expiring1000-" + UUID.randomUUID() + ":" + counted;
    assertThat(receive(onceRouting, countedRollback, Duration.ofSeconds(10))).isEqualTo("Accepted:Rolled back");
    int routingChecks = checks.get(countedRollback) - 1;
    String order = UUID.randomUUID().toString();
    assertThat(receive(onceRouting, "once:" + UUID.randomUUID() + ":" + order, Duration.ofSeconds(10))).isEqualTo("Accepted:Placed");
    String credential = "expiring" + routingChecks + "-" + UUID.randomUUID();

    assertThat(receive(onceRouting, "onceundo:" + credential + ":" + order, Duration.ofSeconds(10))).isEqualTo("Refused:Expired " + credential);

    assertThat(receive(onceRouting, "onceundo:" + UUID.randomUUID() + ":" + order, Duration.ofSeconds(10))).isEqualTo("Accepted:Rolled back");
  }

  /// A retry has a credential of its own, whose id is claimed as well as the message id of the retry
  @Test
  public void retryWithAnotherCredentialGetsTheFirstReply() {
    String order = UUID.randomUUID().toString();
    assertThat(receive(onceRouting, "once:" + UUID.randomUUID() + ":" + order, Duration.ofSeconds(10))).isEqualTo("Accepted:Placed");
    assertThat(receive(onceRouting, "once:" + UUID.randomUUID() + ":" + order, Duration.ofSeconds(10))).isEqualTo("Accepted:Placed");
  }

  @Test
  public void unroutableMessageIsInvalid() {
    assertThat(receive("other:1", Duration.ofSeconds(10))).isEqualTo("Invalid:No route matching request");
  }
}
