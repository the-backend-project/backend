package com.github.thxmasj.backend.core.test;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EventTrigger.trigger;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.InputEvent;
import com.github.thxmasj.backend.core.Listener;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.StateMachine.RejectedEvent;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.core.database.Parameter;
import com.github.thxmasj.backend.core.database.Row;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/// Triggering an event rejected for the state of its entity is retried only if the last event of the entity triggered
/// an action whose timeout hasn't passed, as its outcome, the entity's next event, may take the entity to a state
/// accepting the event. Otherwise it is rejected at once.
@Tag("database")
public class RejectedEventRetryTest {

  enum States implements State { Shut, Opening, Open, Waiting, Inside }

  static EventType<Void, Void> Installed = EventType.of("Installed", UUID.fromString("7c1e5a3b-2d4f-4e8a-9b6c-0f2e4a6c8d11"));
  /// Runs the action opening the gate
  static EventType<String, String> OpeningRequested = EventType.of("Opening requested", UUID.fromString("9e3a7c5d-4f6b-4a0c-8d2e-2b4c6e8a0f22"), DataType.string());
  /// Runs the action opening the gate, with a timeout which has passed as soon as the action is triggered
  static EventType<String, String> HastyOpeningRequested = EventType.of("Hasty opening requested", UUID.fromString("5b7d9f1a-3c5e-4f7a-8b9c-1d3e5f7a9b88"), DataType.string());
  /// The outcome of the actions
  static EventType<String, String> Opened = EventType.of("Opened", UUID.fromString("b05c9e7f-6a8d-4c2e-9f4a-4d6e8a0c2b33"), DataType.string());
  static EventType<Void, Void> Passed = EventType.of("Passed", UUID.fromString("d27e0a9b-8c0f-4e4a-8b6c-6f8a0c2e4d44"));
  /// Triggers [#Arrived] at once, fired by the worker of delayed triggers
  static EventType<UUID, UUID> ArrivalScheduled = EventType.of("Arrival scheduled", UUID.fromString("6e8a0c2b-4d6f-4b8a-9c0e-3a5c7e9b1d99"), DataType.uuid());
  /// Triggers [#OpeningRequested] and then [#Passed] on the gate of the id, in one transaction
  static EventType<UUID, UUID> Escorted = EventType.of("Escorted", UUID.fromString("8a0c2e4d-6f8b-4d0e-9a2c-5b7d9f1a3c11"), DataType.uuid());
  /// The choices of [#Arrived] fired by the worker of delayed triggers, by whether the gate accepted [#Passed]
  static EventType<Void, Void> Admitted = EventType.of("Admitted", UUID.fromString("9b1d3f5e-7a9c-4e1f-8b3d-6c8e0a2b4d22"));
  static EventType<Void, Void> TurnedAway = EventType.of("Turned away", UUID.fromString("ac2e4a6f-8b0d-4f2a-9c4e-7d9f1b3c5e33"));
  /// Triggers [#Passed] on the gate of the id
  static EventType<UUID, UUID> Arrived = EventType.of("Arrived", UUID.fromString("f49a2c0d-0e2b-4a6c-9d8e-8b0c2e4a6f55"), DataType.uuid());

  static Action<String> opening = new Action<>() {
    @Override public String name() {return "Opening";}
    @Override public Duration timeout() {return Duration.ofSeconds(10);}
    @Override public Mono<InputEvent<?>> execute(String data) {
      return Mono.just(new InputEvent<>(Opened, data));
    }
  };

  static Action<String> hastyOpening = new Action<>() {
    @Override public String name() {return "Hasty opening";}
    @Override public Mono<InputEvent<?>> execute(String data) {
      return Mono.just(new InputEvent<>(Opened, data));
    }
    @Override public Duration timeout() {return Duration.ZERO;}
  };

  static EntityType Gate = EntityType.of("Gate", UUID.fromString("1a6c4e2f-2b4d-4f8c-8a0e-0d2f4b6c8e66"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(onEvent(Installed).to(States.Shut).output()),
      States.Shut, List.of(
          onEvent(OpeningRequested).to(States.Opening).assembleInput().trigger(opening).with(d -> d).output(d -> d),
          onEvent(HastyOpeningRequested).to(States.Opening).assembleInput().trigger(hastyOpening).with(d -> d).output(d -> d)
      ),
      States.Opening, List.of(onEvent(Opened).to(States.Open).assembleInput().output(d -> d)),
      States.Open, List.of(onEvent(Passed).to(States.Open).output())
  ));

  static EntityType Visitor = EntityType.of("Visitor", UUID.fromString("3c8e6a4b-4d6f-4a0e-9c2a-2f4b6d8e0a77"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(Arrived).to(States.Inside)
              .assembleInput()
              .trigger(Passed).on(Gate).identifiedBy(gateId -> entityId(gateId))
              .output(d -> d.t1()),
          onEvent(ArrivalScheduled).to(States.Waiting)
              .assembleInput()
              .trigger(Arrived).with(gateId -> gateId).after(_ -> Duration.ZERO)
              .output(d -> d),
          onEvent(Escorted).to(States.Inside)
              .assembleInput()
              .trigger(OpeningRequested).with(_ -> "open").on(Gate).identifiedBy(gateId -> entityId(gateId))
              .trigger(Passed).on(Gate).identifiedBy(t -> entityId(t.t1()))
              .output(d -> d.t1().t1())
      ),
      // The transition handles the rejection of the event it triggers
      States.Waiting, List.of(
          onEvent(Arrived).toSelf()
              .assembleInput()
              .trigger(Passed).on(Gate).identifiedBy(gateId -> entityId(gateId))
              .when(d -> d.t2().isRejected()).then(onEvent(TurnedAway).to(States.Inside).output(), _ -> null)
              .otherwise(onEvent(Admitted).to(States.Inside).output(), _ -> null)
      ),
      States.Inside, List.of(onEvent(Arrived).to(States.Inside).assembleInput().output(d -> d))
  ));

  /// Completes when an event of the type is stored by a transaction of the correlation id
  record Stored(String correlationId, String eventType, CompletableFuture<Void> stored) implements Listener {
    Stored(String correlationId, String eventType) {
      this(correlationId, eventType, new CompletableFuture<>());
    }
    @Override public void changeAccepted(String id, List<Change> changes) {
      if (id.equals(correlationId) && changes.stream().anyMatch(c -> c.event() != null && c.event().type().equals(eventType)))
        stored.complete(null);
    }
  }

  /// The reads of the event logs of entities by their ids, counted by entity id. A retry subscribes to the read again,
  /// which is counted too.
  record Reads(Map<UUID, AtomicInteger> counts, Map<UUID, IntConsumer> onRead) {
    Reads() {
      this(new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
    }

    int of(UUID entityId) {
      return counts.getOrDefault(entityId, new AtomicInteger()).get();
    }

    DatabaseClient counting(DatabaseClient client) {
      return new DatabaseClient() {
        @Override
        public <T> Mono<T> one(String name, String sql, Map<String, Parameter<?>> parameters, Function<Row, T> rowMapper) {
          return client.one(name, sql, parameters, rowMapper);
        }

        @Override
        public <T> Flux<T> all(String name, String sql, Map<String, Parameter<?>> parameters, Function<Row, T> rowMapper) {
          if (!name.equals("EventsByEntityId") || !(parameters.get("entityId").value() instanceof UUID entityId))
            return client.all(name, sql, parameters, rowMapper);
          return Flux.defer(() -> {
            int count = counts.computeIfAbsent(entityId, _ -> new AtomicInteger()).incrementAndGet();
            onRead.getOrDefault(entityId, _ -> {}).accept(count);
            return client.all(name, sql, parameters, rowMapper);
          });
        }

        @Override
        public Mono<Integer> update(String name, String sql, Map<String, Parameter<?>> parameters) {
          return client.update(name, sql, parameters);
        }
      };
    }
  }

  @Test
  public void eventRejectedWhileTheOutcomeOfAnActionIsPendingIsAcceptedOnceTheOutcomeIsStored() {
    String correlationId = UUID.randomUUID().toString();
    Stored opened = new Stored(correlationId, Opened.name());
    Reads reads = new Reads();
    // The outcome of the action is held until it is released
    CompletableFuture<Void> released = new CompletableFuture<>();
    StateMachine machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(Gate, Visitor),
        reads.counting(Init.client()),
        Clock.systemUTC(),
        opened,
        keys -> keys.contains(correlationId + "-" + Opened.id()) ? Mono.fromFuture(released) : Mono.empty()
    );
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    machine.onEvent(trigger(OpeningRequested, Gate, gateId).withCorrelationId(correlationId), "open").blockFirst(Duration.ofSeconds(20));
    int readsBefore = reads.of(gateId);
    // The first read for the visitor finds the gate opening, so the event is rejected. The second one, the first
    // retry, releases the outcome of the action, and reads the log once the outcome is stored.
    var firstReadAt = new java.util.concurrent.atomic.AtomicReference<java.time.Instant>();
    reads.onRead().put(gateId, count -> {
      if (count == readsBefore + 1)
        firstReadAt.set(java.time.Instant.now());
      if (count == readsBefore + 2) {
        released.complete(null);
        opened.stored().orTimeout(20, TimeUnit.SECONDS).join();
      }
    });

    Event<?> arrived = machine.onEvent(trigger(Arrived, Visitor), gateId).blockFirst(Duration.ofSeconds(20));

    assertEquals(gateId, arrived.getUnmarshalledData());
    assertEquals(readsBefore + 2, reads.of(gateId));
    // The whole event is processed again, from a new timestamp, not that of the attempt which was rejected, which was
    // taken before the gate was read for it
    assertTrue(arrived.timestamp().toInstant().isAfter(firstReadAt.get()), arrived.timestamp() + " not after " + firstReadAt.get());
  }

  @Test
  public void eventRejectedWhenNoOutcomeOfAnActionIsPendingIsNotTriedAgain() {
    Reads reads = new Reads();
    StateMachine machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(Gate, Visitor),
        reads.counting(Init.client()),
        Clock.systemUTC(),
        new Logger("Test"),
        _ -> Mono.empty()
    );
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    int readsBefore = reads.of(gateId);

    RejectedEvent rejected = assertThrows(
        RejectedEvent.class,
        () -> machine.onEvent(trigger(Arrived, Visitor), gateId).blockFirst(Duration.ofSeconds(20))
    );

    assertEquals(Passed, rejected.eventType());
    assertFalse(rejected.canRetry());
    assertEquals(readsBefore + 1, reads.of(gateId));
  }

  @Test
  public void eventRejectedOnceTheTimeoutOfThePendingActionHasPassedIsNotTriedAgain() {
    String correlationId = UUID.randomUUID().toString();
    Reads reads = new Reads();
    // The outcome of the action is held until the end of the test, so it is pending when the event is triggered
    CompletableFuture<Void> released = new CompletableFuture<>();
    StateMachine machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(Gate, Visitor),
        reads.counting(Init.client()),
        Clock.systemUTC(),
        new Logger("Test"),
        keys -> keys.contains(correlationId + "-" + Opened.id()) ? Mono.fromFuture(released) : Mono.empty()
    );
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    machine.onEvent(trigger(HastyOpeningRequested, Gate, gateId).withCorrelationId(correlationId), "open").blockFirst(Duration.ofSeconds(20));
    int readsBefore = reads.of(gateId);

    try {
      RejectedEvent rejected = assertThrows(
          RejectedEvent.class,
          () -> machine.onEvent(trigger(Arrived, Visitor), gateId).blockFirst(Duration.ofSeconds(20))
      );

      assertEquals(Passed, rejected.eventType());
      assertFalse(rejected.canRetry());
      assertEquals(readsBefore + 1, reads.of(gateId));
    } finally {
      released.complete(null);
    }
  }

  /// The workers handle one trigger at a time, so an event they fire isn't triggered again while the outcome of an
  /// action is pending, which could hold up the other triggers. Nor does the transition handle the rejection, which it
  /// does otherwise: the delayed trigger is left to be fired again later, which isn't a failure.
  @Test
  public void eventRejectedInTheProcessingOfADelayedTriggerIsLeftToBeFiredAgain() throws Exception {
    String schema = UUID.randomUUID().toString();
    String correlationId = UUID.randomUUID().toString();
    Reads reads = new Reads();
    CompletableFuture<Throwable> failed = new CompletableFuture<>();
    Stored admitted = new Stored("*", Admitted.name());
    // The outcome of the first gate's action is held until the end of the test, so it is pending when the event is
    // triggered
    CompletableFuture<Void> released = new CompletableFuture<>();
    StateMachine machine = Init.stateMachine(
        schema,
        List.of(Gate, Visitor),
        reads.counting(Init.client()),
        Clock.systemUTC(),
        new Listener() {
          @Override public void processNextDelayedTriggerFailed(Throwable t) {failed.complete(t);}
          @Override public void changeAccepted(String id, List<Change> changes) {admitted.changeAccepted("*", changes);}
        },
        keys -> keys.contains(correlationId + "-" + Opened.id()) ? Mono.fromFuture(released) : Mono.empty()
    );
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    machine.onEvent(trigger(OpeningRequested, Gate, gateId).withCorrelationId(correlationId), "open").blockFirst(Duration.ofSeconds(20));
    // A second gate, which opens
    UUID openGateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    machine.onEvent(trigger(OpeningRequested, Gate, openGateId), "open").blockFirst(Duration.ofSeconds(20));
    int readsBefore = reads.of(gateId);
    // Once the worker has read the first gate for the first visitor, a second visitor is scheduled at the open gate.
    // The worker handles one trigger at a time, so the second visitor is admitted after the first visitor's trigger
    // is done with.
    CompletableFuture<Void> firstRead = new CompletableFuture<>();
    reads.onRead().put(gateId, count -> {
      if (count == readsBefore + 1)
        firstRead.complete(null);
    });

    try {
      UUID visitorId = machine.onEvent(trigger(ArrivalScheduled, Visitor), gateId).blockFirst(Duration.ofSeconds(20)).entityId();
      firstRead.get(20, TimeUnit.SECONDS);
      machine.onEvent(trigger(ArrivalScheduled, Visitor), openGateId).blockFirst(Duration.ofSeconds(20));
      admitted.stored().get(20, TimeUnit.SECONDS);

      assertEquals(readsBefore + 1, reads.of(gateId));
      // The rejection wasn't handled, so the trigger wasn't fired: it is left to be fired again
      assertEquals(1, delayedTriggerCount(schema, visitorId));
      // Which isn't a failure
      assertFalse(failed.isDone(), () -> "Failed: " + failed.join());
    } finally {
      released.complete(null);
    }
  }

  /// An action triggered in the same transaction runs only after the transaction is stored, so a rejected event
  /// triggered on its entity isn't retried while waiting for its outcome, which can't come
  @Test
  public void eventRejectedForAnActionOfTheSameTransactionIsNotTriedAgain() {
    Reads reads = new Reads();
    StateMachine machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(Gate, Visitor),
        reads.counting(Init.client()),
        Clock.systemUTC(),
        new Logger("Test"),
        _ -> Mono.empty()
    );
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    int readsBefore = reads.of(gateId);

    RejectedEvent rejected = assertThrows(
        RejectedEvent.class,
        () -> machine.onEvent(trigger(Escorted, Visitor), gateId).blockFirst(Duration.ofSeconds(20))
    );

    assertEquals(Passed, rejected.eventType());
    assertFalse(rejected.canRetry());
    // Read once, for the opening, as the log is then taken from the transaction
    assertEquals(readsBefore + 1, reads.of(gateId));
  }

  private static int delayedTriggerCount(String schema, UUID entityId) {
    return Init.client().sql("SELECT CAST(COUNT(*) AS INT) AS N FROM \"" + schema + "\".\"DelayedTrigger\" WHERE EntityId=:entityId")
        .name("Test.DelayedTriggers")
        .bind("entityId", entityId)
        .map(row -> row.get("N", Integer.class))
        .one()
        .block();
  }

}
