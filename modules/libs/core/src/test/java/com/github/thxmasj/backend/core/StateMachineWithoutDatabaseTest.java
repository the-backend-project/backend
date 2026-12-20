package com.github.thxmasj.backend.core;

import static com.github.thxmasj.backend.core.EntitySelector.CreationMode.CreateIfNotExists;
import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EventTrigger.trigger;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/// A state machine without a database, which runs entity types that store nothing, and refuses those which could
public class StateMachineWithoutDatabaseTest {

  enum States implements State { Served, Open, Waiting, Closed }

  static final EventType<String, String> PageRequested = EventType.of("Page requested", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c01"), DataType.string());
  static final EventType<String, String> ArticleFetched = EventType.of("Article fetched", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c02"), DataType.string());

  /// A page view, of the session only, which reads its article, of the session only too
  static final EntityType.NotStored Page = EntityType.notStored("Page", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c03"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(PageRequested).to(States.Served)
              .assembleInput()
              .trigger(ArticleFetched).with(path -> "# " + path).on(StateMachineWithoutDatabaseTest.Article).identifiedBy(EntitySelector.newEntityId())
              .output(d -> "<html>" + d.t1() + "</html>")
      ),
      States.Served, List.of()
  ));
  static final EntityType.NotStored Article = EntityType.notStored("Article", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c04"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(onEvent(ArticleFetched).to(States.Served).assembleInput().output(markdown -> markdown)),
      States.Served, List.of()
  ));

  static final EventType<Void, Void> Opened = EventType.of("Opened", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c05"));
  static final EventType<Void, Void> Closed = EventType.of("Closed", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c06"));

  /// Stores its events
  static final EntityType Ledger = EntityType.of("Ledger", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c07"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(onEvent(Opened).to(States.Open).output()),
      States.Open, List.of()
  ));

  /// Closes itself after a while
  static final EntityType Lease = EntityType.of("Lease", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c08"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(onEvent(Opened).to(States.Open).trigger(Closed).after(_ -> Duration.ofMinutes(1)).output()),
      States.Open, List.of(onEvent(Closed).to(States.Closed).output()),
      States.Closed, List.of()
  ));

  static final EventType<UUID, UUID> LeaseReferenced = IndexEntityType.referenceEventType("Lease referenced", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c09"));
  static final EventType<UUID, UUID> CloseRequested = EventType.of("Close requested", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c0a"), DataType.uuid());

  /// Closes once a lease it references is closed
  static final EntityType Batch = EntityType.of("Batch", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c0b"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(onEvent(Opened).to(States.Open).output()),
      States.Open, List.of(
          onEvent(CloseRequested).to(States.Waiting)
              .assemble(c -> tuple(c.input(), c.log().entityId()))
              .trigger(Closed).when(LeaseReferenced, t -> t.t1()).is(Closed).with(_ -> null)
              .on(StateMachineWithoutDatabaseTest.Batch).identifiedBy(t -> entityId((UUID) t.t2()))
              .output(d -> d.t1())
      ),
      States.Waiting, List.of(onEvent(Closed).to(States.Closed).output()),
      States.Closed, List.of()
  ));

  static final EventType<String, String> NameClaimed = EventType.of("Name claimed", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c0c"), DataType.string());
  static final IdEntityType Names = IdEntityType.of("Names", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c0d"), NameClaimed);
  static final EventType<String, String> Registered = EventType.of("Registered", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c0e"), DataType.string());

  /// Claims a name, of the session only, but on an id entity type, whose events are stored
  static final EntityType.NotStored Registration = EntityType.notStored("Registration", UUID.fromString("6d0b1c3e-5f2a-4e8b-9c7d-1a3e5f7b9c0f"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(Registered).to(States.Open)
              .assemble(c -> tuple(c.input(), c.entityId()))
              .trigger(NameClaimed).with(d -> d.t1()).on(Names).identifiedBy(d -> entityId(d.t2(), CreateIfNotExists))
              .output(d -> d.t1().t1())
      ),
      States.Open, List.of()
  ));

  @Test
  public void startsAnswersAndStopsWithoutADatabase() throws Exception {
    try (var machine = StateMachine.builder(List.of(Page)).build()) {
      Event<?> served = machine.onEvent(trigger(PageRequested, Page), "about").blockFirst(Duration.ofSeconds(10));
      assertThat(served.getUnmarshalledData()).isEqualTo("<html>about</html>");
    }
  }

  /// As a read of an entity which isn't stored is with a database
  @Test
  public void anEntityNotInTheSessionIsUnknown() throws Exception {
    try (var machine = StateMachine.builder(List.of(Page)).build()) {
      assertThatThrownBy(() -> machine.onEvent(trigger(PageRequested, Page, UUID.randomUUID()), "about").blockFirst(Duration.ofSeconds(10)))
          .hasMessageContaining("Unknown entity: Page");
    }
  }

  @Test
  public void refusesAStoredTransition() {
    assertThatThrownBy(() -> StateMachine.builder(List.of(Page, Ledger)).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Entity type Ledger could store, but the state machine has no database")
        .hasMessageContaining("the transition on Opened stores its event")
        .hasMessageNotContaining("Entity type Page");
  }

  @Test
  public void refusesADelayedTrigger() {
    assertThatThrownBy(() -> StateMachine.builder(List.of(Lease)).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Entity type Lease could store")
        .hasMessageContaining("the transition on Opened has a delayed trigger");
  }

  @Test
  public void refusesAConditionalTrigger() {
    assertThatThrownBy(() -> StateMachine.builder(List.of(Batch)).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Entity type Batch could store")
        .hasMessageContaining("the transition on Close requested has a conditional trigger");
  }

  /// The trigger of an entity of the session only on an id entity type is refused whether the state machine has a
  /// database or not, and without one the id entity type, whose events are stored, is too
  @Test
  public void refusesATriggerOnAnIdEntityType() {
    assertThatThrownBy(() -> StateMachine.builder(List.of(Registration)).build())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("entity type Registration")
        .hasMessageContaining("the id entity type Names");
  }

  @Test
  public void refusesToCreateASchema() {
    assertThatThrownBy(() -> StateMachine.builder(List.of(Page)).createSchema(null, "role"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("without a database");
  }

}
