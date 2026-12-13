package com.github.thxmasj.backend.transport.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.Validated;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/// A request definition refuses what its transitions can't be made of, whatever the transport, here with messages that
/// are plain strings
public class RequestDefinitionTest {

  private static final InboxRequest ORDERS = new Request("Orders");
  private static final EntityType INVOICES = entityType("Invoices");
  private static final EventType<String, ?> ORDER_PLACED = EventType.of("Order placed", UUID.randomUUID(), com.github.thxmasj.backend.core.DataType.string());

  private static EntityType entityType(String name) {
    return EntityType.of(name, UUID.randomUUID(), () -> Map.<State, List<TransitionModel<?, ?>>>of());
  }

  /// An inbox request without transitions, which the definitions don't need
  private record Request(String name, UUID id) implements InboxRequest {

    Request(String name) {
      this(name, UUID.randomUUID());
    }

    @Override
    public Map<State, List<TransitionModel<?, ?>>> transitions() {
      return Map.of();
    }
  }

  private interface NotStoredRequest extends InboxRequest, EntityType.NotStored {}

  private static Route<String, String> route(java.util.function.Predicate<String> content) {
    return new Route<>(content, (_, _) -> Validated.<EntitySelector>valid(null));
  }

  private static InboxProcess<String, String, String> process(EntityType entityType) {
    return process(null, entityType);
  }

  private static InboxProcess<String, String, String> process(String description, EntityType entityType) {
    return new InboxProcess<>(description, ORDER_PLACED, entityType, RoutedRequest::body);
  }

  private static Checks<String, String, String> checks(boolean dedupe, boolean authorize, List<Route<String, String>> routes) {
    return new Checks<>(
        Validated::valid,
        dedupe ? (_, body) -> Validated.valid(body) : null,
        authorize ? (_, _) -> Authorization.authorized("alice") : null,
        routes
    );
  }

  private static InboxRollback<String, String> rollback(boolean authorize) {
    return new InboxRollback<>(m -> m.startsWith("undo:"), checks(true, authorize, null), UnaryOperator.identity());
  }

  private static RequestDefinition<String, String, String, String> definition(
      InboxRequest entityType,
      Checks<String, String, String> checks,
      List<InboxProcess<String, String, ?>> processes,
      InboxRollback<String, String> rollback
  ) {
    return new RequestDefinition<>(
        entityType,
        m -> m.startsWith("order:"),
        checks,
        processes,
        UnaryOperator.identity(),
        List.of(),
        rollback,
        UnaryOperator.identity(),
        UnaryOperator.identity(),
        _ -> false
    );
  }

  @Test
  public void validDefinition() {
    assertThatCode(() -> definition(ORDERS, checks(true, true, List.of(route(null))), List.of(process(ORDERS)), rollback(true)))
        .doesNotThrowAnyException();
  }

  @Test
  public void needsAProcess() {
    assertThatThrownBy(() -> definition(ORDERS, checks(false, false, List.of()), List.of(), null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The process of the request Orders is missing");
  }

  @Test
  public void needsARouteForEachProcess() {
    assertThatThrownBy(() -> definition(ORDERS, checks(false, false, List.of(route(null), route(null))), List.of(process(ORDERS)), null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("a route for each process");
  }

  @Test
  public void processWithoutContentPredicateIsLast() {
    assertThatThrownBy(() -> definition(ORDERS, checks(false, false, List.of(route(null), route(_ -> true))), List.of(process(ORDERS), process(ORDERS)), null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("without a content predicate must be the last one");
  }

  @Test
  public void contentPredicateIsDescribed() {
    assertThatThrownBy(() -> definition(ORDERS, checks(false, false, List.of(route(_ -> true), route(null))), List.of(process(ORDERS), process(ORDERS)), null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("A process of the request Orders with a content predicate needs a description of it");
  }

  @Test
  public void noDescriptionWithoutContentPredicate() {
    assertThatThrownBy(() -> definition(ORDERS, checks(false, false, List.of(route(null))), List.of(process("all", ORDERS)), null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("A process of the request Orders without a content predicate can't have a description of one");
  }

  @Test
  public void notStoredIsNotDeduplicated() {
    InboxRequest notStored = new NotStoredRequest() {
      public String name() {return "Health";}
      public UUID id() {return UUID.randomUUID();}
      public Map<State, List<TransitionModel<?, ?>>> transitions() {return Map.of();}
    };
    assertThatThrownBy(() -> definition(notStored, checks(true, false, List.of(route(null))), List.of(process(ORDERS)), null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("can't be deduplicated");
  }

  @Test
  public void rollbackNeedsDeduplication() {
    assertThatThrownBy(() -> definition(ORDERS, checks(false, false, List.of(route(null))), List.of(process(ORDERS)), rollback(false)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("can't have a rollback");
  }

  @Test
  public void rollbackNeedsOneEntityType() {
    assertThatThrownBy(() -> definition(ORDERS, checks(true, false, List.of(route(_ -> true), route(null))), List.of(process("all", ORDERS), process(INVOICES)), rollback(false)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must have the same entity type");
  }

  @Test
  public void rollbackIsAuthorizedLikeTheRequest() {
    assertThatThrownBy(() -> definition(ORDERS, checks(true, true, List.of(route(null))), List.of(process(ORDERS)), rollback(false)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("needs an authorizer");
    assertThatThrownBy(() -> definition(ORDERS, checks(true, false, List.of(route(null))), List.of(process(ORDERS)), rollback(true)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("can't have an authorizer");
  }

  @Test
  public void rollbackNeedsAMessageIdAndNoRoutes() {
    assertThatThrownBy(() -> new InboxRollback<>(_ -> true, checks(false, false, null), UnaryOperator.<String>identity()))
        .isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new InboxRollback<>(_ -> true, checks(true, false, List.of(route(null))), UnaryOperator.<String>identity()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void refusedSubjectTellsTheRefusal() {
    assertThatThrownBy(() -> Authorization.<String>refused("token expired").subject())
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Not authorized: token expired");
    assertThat(Authorization.<String>authorized("alice").subject()).isEqualTo("alice");
  }

  /// A message id is the subject's, so a message can't be authorized for no subject
  @Test
  public void authorizedNeedsASubject() {
    assertThatThrownBy(() -> Authorization.<String>authorized(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("subject");
  }
}
