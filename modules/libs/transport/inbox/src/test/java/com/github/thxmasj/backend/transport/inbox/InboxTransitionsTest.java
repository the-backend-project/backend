package com.github.thxmasj.backend.transport.inbox;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.Validated;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/// The transitions of an inbox request reject a message as unauthorized only if the request has an authorizer, which
/// is the only way a message can be refused, and claim one-time ids only if the authorizer may give them
public class InboxTransitionsTest {

  private static final InboxEventTypes<String, String, String> EVENT_TYPES =
      InboxEventTypes.of(DataType.string(), DataType.string(), DataType.string());

  private static final InboxTransport<String, String, String> TRANSPORT = new InboxTransport<>(
      EVENT_TYPES,
      new Replies<>() {
        @Override
        public String reply(Kind kind, String detail, EventReference reference, String correlationId, ZonedDateTime timestamp) {
          return kind + ":" + detail;
        }

        @Override
        public String refused(String refusal, String correlationId, ZonedDateTime timestamp) {
          return "Refused:" + refusal;
        }
      },
      "String message",
      "Add it to the replies of the request"
  );

  private static final EventType<String, ?> ORDER_PLACED = EventType.of("Order placed", UUID.randomUUID(), DataType.string());

  /// An inbox request without transitions of its own, whose transitions the test makes of its definition
  private record Request(String name, UUID id) implements InboxRequest {

    @Override
    public Map<State, List<TransitionModel<?, ?>>> transitions() {
      return Map.of();
    }
  }

  private static final InboxRequest ORDERS = new Request("Orders", UUID.randomUUID());

  private static Checks<String, String, String> checks(boolean authorize, List<Route<String, String>> routes) {
    return checks(authorize ? (_, _) -> Authorization.authorized("alice") : null, routes);
  }

  private static Checks<String, String, String> checks(BiFunction<String, String, Authorization<String>> authorizer, List<Route<String, String>> routes) {
    return new Checks<>(Validated::valid, (_, body) -> Validated.valid(body), authorizer, routes);
  }

  private static Map<State, List<TransitionModel<?, ?>>> transitions(boolean authorize) {
    return transitions(authorize ? (_, _) -> Authorization.authorized("alice") : null);
  }

  private static Map<State, List<TransitionModel<?, ?>>> transitions(BiFunction<String, String, Authorization<String>> authorizer) {
    return InboxTransitions.of(
        new RequestDefinition<>(
            ORDERS,
            m -> m.startsWith("order:"),
            checks(authorizer, List.of(new Route<>(null, (_, _) -> Validated.<EntitySelector>valid(null)))),
            List.of(new InboxProcess<>(null, ORDER_PLACED, ORDERS, RoutedRequest::body)),
            UnaryOperator.identity(),
            List.of(),
            new InboxRollback<>(m -> m.startsWith("undo:"), checks(authorizer, null), UnaryOperator.identity()),
            UnaryOperator.identity(),
            UnaryOperator.identity(),
            _ -> false
        ),
        TRANSPORT
    );
  }

  /// The event types of the choices of the transitions of a received request and a received rollback
  private static List<List<EventType<?, ?>>> choices(Map<State, List<TransitionModel<?, ?>>> transitions) {
    return transitions.get(Begin).stream()
        .map(transition -> transition.filters().stream()
            .<EventType<?, ?>>map(filter -> filter.alternative().model().eventType())
            .toList())
        .toList();
  }

  @Test
  public void withoutAuthorizerNoRequestIsRejectedAsUnauthorized() {
    assertThat(choices(transitions(false)))
        .hasSize(2)
        .allSatisfy(choices -> assertThat(choices)
            .contains(EVENT_TYPES.requestRejectedAsInvalid())
            .doesNotContain(EVENT_TYPES.requestRejectedAsUnauthorized()));
  }

  @Test
  public void withAuthorizerARequestIsRejectedAsUnauthorized() {
    assertThat(choices(transitions(true)))
        .hasSize(2)
        .allSatisfy(choices -> assertThat(choices)
            .contains(EVENT_TYPES.requestRejectedAsInvalid(), EVENT_TYPES.requestRejectedAsUnauthorized()));
  }

  /// An authorizer which doesn't say it may authorize once, e.g. of bearer tokens, gives no transitions claiming
  /// one-time ids
  @Test
  public void withAuthorizerWhichMayNotAuthorizeOnceNoOneTimeIdIsClaimed() {
    assertThat(choices(transitions(true)))
        .hasSize(2)
        .allSatisfy(choices -> assertThat(choices)
            .doesNotContain(EVENT_TYPES.requestAuthorizedOnce(), EVENT_TYPES.rollbackRequestAuthorizedOnce()));
  }

  /// An authorizer which may authorize once gives a request and a rollback the transitions claiming its one-time ids
  @Test
  public void withAuthorizerWhichMayAuthorizeOnceOneTimeIdsAreClaimed() {
    var choices = choices(transitions(Authorizer.once((_, _) -> Authorization.authorizedOnce("alice", "proof", "reused"))));

    assertThat(choices).hasSize(2);
    assertThat(choices.getFirst()).contains(EVENT_TYPES.requestAuthorizedOnce(), EVENT_TYPES.requestRejectedAsUnauthorized());
    assertThat(choices.getLast()).contains(EVENT_TYPES.rollbackRequestAuthorizedOnce());
  }
}
