package com.github.thxmasj.backend.core.test;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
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
import com.github.thxmasj.backend.core.IndexEntityType;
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
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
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
/// accepting the event, or triggered an event running such an action on another entity, whose outcome may trigger the
/// entity's next event. Otherwise it is rejected at once. An event fired by a worker, of a delayed or conditional
/// trigger, isn't retried: a transition which handles the rejection handles it at once, and a trigger whose event, or
/// an event its transition triggers, is rejected without being handled, is deleted, and told the listener as rejected,
/// not as a failure.
@Tag("database")
public class RejectedEventRetryTest {

  enum States implements State { Shut, Opening, Open, Waiting, Inside, Strolling, Lost }

  static EventType<Void, Void> Installed = EventType.of("Installed", UUID.fromString("7c1e5a3b-2d4f-4e8a-9b6c-0f2e4a6c8d11"));
  /// Runs the action opening the gate
  static EventType<String, String> OpeningRequested = EventType.of("Opening requested", UUID.fromString("9e3a7c5d-4f6b-4a0c-8d2e-2b4c6e8a0f22"), DataType.string());
  /// Runs the action opening the gate, with a timeout of a second, which the test lets pass at once by moving the clock
  static EventType<String, String> HastyOpeningRequested = EventType.of("Hasty opening requested", UUID.fromString("5b7d9f1a-3c5e-4f7a-8b9c-1d3e5f7a9b88"), DataType.string());
  /// Runs the action opening the gate, with a timeout of a second, after which [#OpeningTimedOut] opens the gate, as
  /// the timeout of an outbox request moves it on
  static EventType<String, String> TimedOpeningRequested = EventType.of("Timed opening requested", UUID.fromString("2c4e6a8c-0e2a-4c4e-9a6c-8e0a2c4e6a09"), DataType.string());
  /// Opens the gate once the timeout of the action opening it has passed, fired by the worker of delayed triggers
  static EventType<Void, Void> OpeningTimedOut = EventType.of("Opening timed out", UUID.fromString("3d5f7b9d-1f3b-4d5f-8b7d-9f1b3d5f7b0a"));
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
  /// Triggers [#Arrived] on the visitor once the gate of the id is opening or open, fired by the worker of conditional
  /// triggers
  static EventType<UUID, UUID> ArrivalAtSignal = EventType.of("Arrival at signal", UUID.fromString("0d2f4b6c-8e0a-4c2e-9a4c-6e8a0c2e4f66"), DataType.uuid());
  /// The gate is opened by a keeper, whom it calls with [#KeeperAsked], which runs the action asking the keeper
  static EventType<Void, Void> KeeperCalled = EventType.of("Keeper called", UUID.fromString("1e3a5c7e-9b1d-4f3a-8c5e-7f9b1d3f5a77"));
  static EventType<UUID, UUID> KeeperAsked = EventType.of("Keeper asked", UUID.fromString("2f4b6d8f-0c2e-4a4b-9d6f-8a0c2e4a6b88"), DataType.uuid());
  /// The outcome of the action asking the keeper, which triggers [#Opened] on the gate of the id
  static EventType<UUID, UUID> KeeperAnswered = EventType.of("Keeper answered", UUID.fromString("3a5c7e9a-1d3f-4b5c-8e7a-9b1d3f5b7c99"), DataType.uuid());
  /// The gate calls a bystander with [#BystanderAsked], which runs an action whose outcome, [#BystanderAnswered],
  /// triggers nothing on the gate
  static EventType<Void, Void> BystanderCalled = EventType.of("Bystander called", UUID.fromString("7e9a1c3e-5b7d-4f9a-8c1e-3f5b7d9f1acc"));
  static EventType<UUID, UUID> BystanderAsked = EventType.of("Bystander asked", UUID.fromString("8f0b2d4f-6c8e-4a0b-9d2f-4a6c8e0a2bdd"), DataType.uuid());
  static EventType<UUID, UUID> BystanderAnswered = EventType.of("Bystander answered", UUID.fromString("9a1c3e5a-7d9f-4b1c-8e3a-5b7d9f1b3cee"), DataType.uuid());
  /// Triggers [#Arrived] at once, fired by the worker of delayed triggers, whose transition doesn't handle the
  /// rejection of [#Passed]
  static EventType<UUID, UUID> StrollScheduled = EventType.of("Stroll scheduled", UUID.fromString("ab3d5f7b-9e1a-4c3d-8f5b-7d9f1b3d5f01"), DataType.uuid());
  /// Triggers [#Arrived] once the gate of the id is opening or open, fired by the worker of conditional triggers, whose
  /// transition doesn't handle the rejection of [#Passed]
  static EventType<UUID, UUID> StrollAtSignal = EventType.of("Stroll at signal", UUID.fromString("bc4e6a8c-0f2b-4d4e-9a6c-8e0a2c4e6a02"), DataType.uuid());
  /// Triggers [#Arrived], which the visitor then rejects itself, fired by the worker of delayed triggers
  static EventType<UUID, UUID> LostScheduled = EventType.of("Lost scheduled", UUID.fromString("cd5f7b9d-1a3c-4e5f-8b7d-9f1b3d5f7b03"), DataType.uuid());
  /// Triggers [#Arrived], which the visitor then rejects itself, once the gate of the id is opening or open, fired by
  /// the worker of conditional triggers
  static EventType<UUID, UUID> LostAtSignal = EventType.of("Lost at signal", UUID.fromString("de6a8c0e-2b4d-4f6a-9c8e-0a2c4e6a8c04"), DataType.uuid());
  /// The gate calls a confused keeper with [#ConfusedKeeperAsked], which runs an action whose outcome,
  /// [#ConfusedKeeperAnswered], triggers [#Passed] on the gate, which the opening gate rejects
  static EventType<Void, Void> ConfusedKeeperCalled = EventType.of("Confused keeper called", UUID.fromString("ef7b9d1f-3c5e-4a7b-8d9f-1b3d5f7b9d05"), DataType.none());
  static EventType<UUID, UUID> ConfusedKeeperAsked = EventType.of("Confused keeper asked", UUID.fromString("f08c0e2a-4d6f-4b8c-9e0a-2c4e6a8c0e06"), DataType.uuid());
  static EventType<UUID, UUID> ConfusedKeeperAnswered = EventType.of("Confused keeper answered", UUID.fromString("019d1f3b-5e7a-4c9d-8f1b-3d5f7b9d1f07"), DataType.uuid());
  /// References a gate by its id, for the conditions of the conditional triggers
  static EventType<UUID, UUID> GateReferenced = IndexEntityType.referenceEventType("Gate referenced", UUID.fromString("4b6d8f0b-2e4a-4c6d-9f8b-0c2e4a6c8daa"));

  static Action<String> opening = new Action<>() {
    @Override public String name() {return "Opening";}
    @Override public List<EventType<?, ?>> outcomes() {return List.of(Opened);}
    @Override public Duration timeout() {return Duration.ofSeconds(10);}
    @Override public Mono<InputEvent<?>> execute(String data, Duration timeLeft) {
      return Mono.just(new InputEvent<>(Opened, data));
    }
    @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(Opened, "failed");}
  };

  static Action<String> hastyOpening = new Action<>() {
    @Override public String name() {return "Hasty opening";}
    @Override public List<EventType<?, ?>> outcomes() {return List.of(Opened);}
    @Override public Mono<InputEvent<?>> execute(String data, Duration timeLeft) {
      return Mono.just(new InputEvent<>(Opened, data));
    }
    @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(Opened, "failed");}
    @Override public Duration timeout() {return Duration.ofSeconds(1);}
  };

  static Action<String> timedOpening = new Action<>() {
    @Override public String name() {return "Timed opening";}
    @Override public List<EventType<?, ?>> outcomes() {return List.of(Opened);}
    @Override public Duration timeout() {return Duration.ofSeconds(1);}
    @Override public Mono<InputEvent<?>> execute(String data, Duration timeLeft) {
      return Mono.just(new InputEvent<>(Opened, data));
    }
    @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(Opened, "failed");}
  };

  static Action<UUID> askingKeeper = new Action<>() {
    @Override public String name() {return "Asking keeper";}
    @Override public List<EventType<?, ?>> outcomes() {return List.of(KeeperAnswered);}
    @Override public Duration timeout() {return Duration.ofSeconds(10);}
    @Override public Mono<InputEvent<?>> execute(UUID gateId, Duration timeLeft) {
      return Mono.just(new InputEvent<>(KeeperAnswered, gateId));
    }
    @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(KeeperAnswered, null);}
  };

  static Action<UUID> askingConfusedKeeper = new Action<>() {
    @Override public String name() {return "Asking confused keeper";}
    @Override public List<EventType<?, ?>> outcomes() {return List.of(ConfusedKeeperAnswered);}
    @Override public Duration timeout() {return Duration.ofSeconds(30);}
    @Override public Mono<InputEvent<?>> execute(UUID gateId, Duration timeLeft) {
      return Mono.just(new InputEvent<>(ConfusedKeeperAnswered, gateId));
    }
    @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(ConfusedKeeperAnswered, null);}
  };

  static Action<UUID> askingBystander = new Action<>() {
    @Override public String name() {return "Asking bystander";}
    @Override public List<EventType<?, ?>> outcomes() {return List.of(BystanderAnswered);}
    @Override public Duration timeout() {return Duration.ofSeconds(10);}
    @Override public Mono<InputEvent<?>> execute(UUID gateId, Duration timeLeft) {
      return Mono.just(new InputEvent<>(BystanderAnswered, gateId));
    }
    @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(BystanderAnswered, null);}
  };

  static EntityType Bystander = EntityType.of("Bystander", UUID.fromString("0b2d4f6b-8e0a-4c2d-9f4b-6c8e0a2c4dff"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(onEvent(BystanderAsked).to(States.Opening).assembleInput().trigger(askingBystander).with(d -> d).output(d -> d)),
      States.Opening, List.of(onEvent(BystanderAnswered).to(States.Open).assembleInput().output(d -> d)),
      States.Open, List.of()
  ));

  static IndexEntityType Index = IndexEntityType.of("Index", UUID.fromString("5c7e9a1c-3f5b-4d7e-8a9c-1d3f5b7d9ebb"), GateReferenced);

  /// Has no action of its own, but runs one by triggering an event on the keeper
  static EntityType Keeper = EntityType.of("Keeper", UUID.fromString("6d8f0b2d-4a6c-4e8f-9b0d-2e4a6c8eaf0c"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(onEvent(KeeperAsked).to(States.Opening).assembleInput().trigger(askingKeeper).with(d -> d).output(d -> d)),
      States.Opening, List.of(
          onEvent(KeeperAnswered).to(States.Open)
              .assembleInput()
              .trigger(Opened).with(_ -> "open").on(RejectedEventRetryTest.Gate).identifiedBy(gateId -> entityId(gateId))
              .output(d -> d.t1())
      ),
      States.Open, List.of()
  ));

  /// Its answer triggers [#Passed] on the gate which asked it, which the gate rejects, as it is still opening
  static EntityType ConfusedKeeper = EntityType.of("Confused keeper", UUID.fromString("12ae2f4c-6f8b-4dae-9a2c-4e6a8c0e2a08"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(onEvent(ConfusedKeeperAsked).to(States.Opening).assembleInput().trigger(askingConfusedKeeper).with(d -> d).output(d -> d)),
      States.Opening, List.of(
          onEvent(ConfusedKeeperAnswered).to(States.Open)
              .assembleInput()
              .trigger(Passed).on(RejectedEventRetryTest.Gate).identifiedBy(gateId -> entityId(gateId))
              .output(d -> d.t1())
      ),
      States.Open, List.of()
  ));

  static EntityType Gate = EntityType.of("Gate", UUID.fromString("1a6c4e2f-2b4d-4f8c-8a0e-0d2f4b6c8e66"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(Installed).to(States.Shut)
              .assemble(c -> c.entityId())
              .trigger(GateReferenced).with(id -> id.value()).on(Index).identifiedBy(id -> newEntityId(id))
              .output()
      ),
      States.Shut, List.of(
          onEvent(OpeningRequested).to(States.Opening).assembleInput().trigger(opening).with(d -> d).output(d -> d),
          onEvent(HastyOpeningRequested).to(States.Opening).assembleInput().trigger(hastyOpening).with(d -> d).output(d -> d),
          onEvent(TimedOpeningRequested).to(States.Opening)
              .assembleInput()
              .trigger(timedOpening).with(d -> d)
              .trigger(OpeningTimedOut).after(_ -> timedOpening.timeout())
              .output(d -> d),
          onEvent(BystanderCalled).to(States.Opening)
              .assemble(c -> c.log().entityId())
              .trigger(BystanderAsked).with(gateId -> gateId).on(Bystander).identifiedBy(newEntityId())
              .output(),
          onEvent(KeeperCalled).to(States.Opening)
              .assemble(c -> c.log().entityId())
              .trigger(KeeperAsked).with(gateId -> gateId).on(Keeper).identifiedBy(newEntityId())
              .output(),
          onEvent(ConfusedKeeperCalled).to(States.Opening)
              .assemble(c -> c.log().entityId())
              .trigger(ConfusedKeeperAsked).with(gateId -> gateId).on(ConfusedKeeper).identifiedBy(newEntityId())
              .output()
      ),
      States.Opening, List.of(
          onEvent(Opened).to(States.Open).assembleInput().output(d -> d),
          onEvent(OpeningTimedOut).to(States.Open).output()
      ),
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
          onEvent(ArrivalAtSignal).to(States.Waiting)
              .assembleInput()
              .trigger(Arrived)
              .when(GateReferenced, gateId -> gateId)
              .is(OpeningRequested, Opened)
              .with(gateId -> gateId)
              .on(RejectedEventRetryTest.Visitor)
              .identifiedBy(entityIdFromSession())
              .output(d -> d),
          onEvent(StrollScheduled).to(States.Strolling)
              .assembleInput()
              .trigger(Arrived).with(gateId -> gateId).after(_ -> Duration.ZERO)
              .output(d -> d),
          onEvent(StrollAtSignal).to(States.Strolling)
              .assembleInput()
              .trigger(Arrived)
              .when(GateReferenced, gateId -> gateId)
              .is(OpeningRequested, Opened)
              .with(gateId -> gateId)
              .on(RejectedEventRetryTest.Visitor)
              .identifiedBy(entityIdFromSession())
              .output(d -> d),
          onEvent(LostScheduled).to(States.Lost)
              .assembleInput()
              .trigger(Arrived).with(gateId -> gateId).after(_ -> Duration.ZERO)
              .output(d -> d),
          onEvent(LostAtSignal).to(States.Lost)
              .assembleInput()
              .trigger(Arrived)
              .when(GateReferenced, gateId -> gateId)
              .is(OpeningRequested, Opened)
              .with(gateId -> gateId)
              .on(RejectedEventRetryTest.Visitor)
              .identifiedBy(entityIdFromSession())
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
      // The transition doesn't handle the rejection of the event it triggers
      States.Strolling, List.of(
          onEvent(Arrived).to(States.Inside)
              .assembleInput()
              .trigger(Passed).on(Gate).identifiedBy(gateId -> entityId(gateId))
              .output(d -> d.t1())
      ),
      // Accepts no event
      States.Lost, List.of(),
      States.Inside, List.of(onEvent(Arrived).to(States.Inside).assembleInput().output(d -> d))
  ));

  /// A trigger the listener was told was rejected
  record Rejection(String correlationId, EntityType entityType, EventType<?, ?> eventType, RejectedEvent rejection) {}

  /// What the listener is told by the workers: the events turned away, the triggers rejected, by the ids of their
  /// entities, and the failures
  record Told(StoredOn turnedAway, Map<UUID, CompletableFuture<Rejection>> rejected, List<Throwable> failures) implements Listener {
    Told() {
      this(new StoredOn(TurnedAway.name()), new ConcurrentHashMap<>(), new CopyOnWriteArrayList<>());
    }
    CompletableFuture<Rejection> rejectedOn(UUID entityId) {
      return rejected.computeIfAbsent(entityId, _ -> new CompletableFuture<>());
    }
    @Override public void changeAccepted(String id, List<Change> changes) {turnedAway.changeAccepted(id, changes);}
    @Override public void processNextDelayedTriggerFailed(Throwable t) {failures.add(t);}
    @Override public void transitionFailed(String correlationId, EntityType entityType, UUID entityId, EventType<?, ?> eventType, Throwable failure) {
      failures.add(failure);
    }
    @Override public void triggerRejected(String correlationId, EntityType entityType, UUID entityId, EventType<?, ?> eventType, RejectedEvent rejection) {
      rejectedOn(entityId).complete(new Rejection(correlationId, entityType, eventType, rejection));
    }
  }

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

  /// Completes a future for each entity an event of the type is stored on
  record StoredOn(String eventType, Map<UUID, CompletableFuture<Void>> stored) implements Listener {
    StoredOn(String eventType) {
      this(eventType, new ConcurrentHashMap<>());
    }
    CompletableFuture<Void> on(UUID entityId) {
      return stored.computeIfAbsent(entityId, _ -> new CompletableFuture<>());
    }
    @Override public void changeAccepted(String id, List<Change> changes) {
      changes.stream()
          .filter(c -> c.event() != null && c.event().type().equals(eventType))
          .forEach(c -> on(c.entity().id()).complete(null));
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

  /// The event given to onEvent, not one it triggers, is rejected by its entity's state: the call fails at once,
  /// instead of waiting for events which never come (#426)
  @Test
  public void eventGivenToOnEventWhichItsEntityRejectsFailsTheCallAtOnce() {
    StateMachine machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(Gate, Visitor),
        Init.client(),
        Clock.systemUTC(),
        new Logger("Test"),
        _ -> Mono.empty()
    );
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();

    long start = System.nanoTime();
    RejectedEvent rejected = assertThrows(
        RejectedEvent.class,
        () -> machine.onEvent(trigger(Passed, Gate, gateId), null).blockFirst(Duration.ofSeconds(20))
    );

    assertEquals(Passed, rejected.eventType());
    assertEquals(gateId, rejected.entityId());
    assertTrue(System.nanoTime() - start < Duration.ofSeconds(1).toNanos());
  }

  @Test
  public void eventRejectedOnceTheTimeoutOfThePendingActionHasPassedIsNotTriedAgain() {
    String correlationId = UUID.randomUUID().toString();
    Reads reads = new Reads();
    // The outcome of the action is held until the end of the test, so it is pending when the event is triggered
    CompletableFuture<Void> released = new CompletableFuture<>();
    var clock = new MovableClock();
    StateMachine machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(Gate, Visitor),
        reads.counting(Init.client()),
        clock,
        new Logger("Test"),
        keys -> keys.contains(correlationId + "-" + Opened.id()) ? Mono.fromFuture(released) : Mono.empty()
    );
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    machine.onEvent(trigger(HastyOpeningRequested, Gate, gateId).withCorrelationId(correlationId), "open").blockFirst(Duration.ofSeconds(20));
    // Past the timeout of the action, and the time it counts as pending after it, without waiting for them
    clock.move(hastyOpening.timeout().plusSeconds(3));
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

  /// The action counts as pending for a while after its timeout, so that the event is tried again until a delayed
  /// trigger at the same timeout, which a worker fires only after the timeout has passed, has moved the entity on
  @Test
  public void eventRejectedWhileTheOutcomeOfAnActionIsPendingIsAcceptedOnceADelayedTriggerAtItsTimeoutIsFired() {
    String correlationId = UUID.randomUUID().toString();
    // The outcome of the action is held until the end of the test, so only the delayed trigger opens the gate
    CompletableFuture<Void> released = new CompletableFuture<>();
    StateMachine machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(Gate, Visitor),
        Clock.systemUTC(),
        new Logger("Test"),
        keys -> keys.contains(correlationId + "-" + Opened.id()) ? Mono.fromFuture(released) : Mono.empty()
    );
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    machine.onEvent(trigger(TimedOpeningRequested, Gate, gateId).withCorrelationId(correlationId), "open").blockFirst(Duration.ofSeconds(20));

    try {
      long start = System.nanoTime();
      Event<?> arrived = machine.onEvent(trigger(Arrived, Visitor), gateId).blockFirst(Duration.ofSeconds(20));
      Duration took = Duration.ofNanos(System.nanoTime() - start);

      assertEquals(gateId, arrived.getUnmarshalledData());
      // Accepted after the timeout of the action, when the delayed trigger has opened the gate
      assertTrue(took.compareTo(Duration.ofMillis(500)) >= 0, "Took " + took);
    } finally {
      released.complete(null);
    }
  }

  /// A caller which waits no longer than a timeout gets the rejection a second before the timeout passes, not after
  /// the usual 10 s of retries, so that the transition handles it before the caller gives up (#430)
  @Test
  public void eventRejectedWhileTheOutcomeOfAnActionIsPendingIsTriedAgainUntilASecondBeforeTheCallersTimeout() {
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
    machine.onEvent(trigger(OpeningRequested, Gate, gateId).withCorrelationId(correlationId), "open").blockFirst(Duration.ofSeconds(20));
    int readsBefore = reads.of(gateId);

    try {
      long start = System.nanoTime();
      RejectedEvent rejected = assertThrows(
          RejectedEvent.class,
          () -> machine.onEvent(trigger(Arrived, Visitor), gateId, Duration.ofSeconds(3)).blockFirst(Duration.ofSeconds(20))
      );
      Duration took = Duration.ofNanos(System.nanoTime() - start);

      assertEquals(Passed, rejected.eventType());
      assertFalse(rejected.canRetry());
      // Tried again, with delays of up to half a second and then up to a second, until two seconds have passed. The
      // last attempt then handles the rejection, which takes a moment more, but far less than the usual 10 s of retries.
      assertTrue(reads.of(gateId) > readsBefore + 2, "Read " + (reads.of(gateId) - readsBefore) + " times");
      assertTrue(took.compareTo(Duration.ofSeconds(2)) >= 0, "Took " + took);
      assertTrue(took.compareTo(Duration.ofSeconds(6)) < 0, "Took " + took);
    } finally {
      released.complete(null);
    }
  }

  /// With a timeout of a second or less, the rejection is handled at once
  @Test
  public void eventRejectedWhileTheOutcomeOfAnActionIsPendingIsNotTriedAgainWithinAShortTimeout() {
    String correlationId = UUID.randomUUID().toString();
    Reads reads = new Reads();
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
    machine.onEvent(trigger(OpeningRequested, Gate, gateId).withCorrelationId(correlationId), "open").blockFirst(Duration.ofSeconds(20));
    int readsBefore = reads.of(gateId);

    try {
      RejectedEvent rejected = assertThrows(
          RejectedEvent.class,
          () -> machine.onEvent(trigger(Arrived, Visitor), gateId, Duration.ofSeconds(1)).blockFirst(Duration.ofSeconds(20))
      );

      assertEquals(Passed, rejected.eventType());
      assertFalse(rejected.canRetry());
      assertEquals(readsBefore + 1, reads.of(gateId));
    } finally {
      released.complete(null);
    }
  }

  @Test
  public void negativeOrNullTimeoutFailsTheFlux() {
    StateMachine machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(Gate, Visitor),
        Init.client(),
        Clock.systemUTC(),
        new Logger("Test"),
        _ -> Mono.empty()
    );

    // Through the flux, as a target the state machine doesn't run is
    var negative = machine.onEvent(trigger(Arrived, Visitor), UUID.randomUUID(), Duration.ofSeconds(-1));
    assertThrows(IllegalArgumentException.class, () -> negative.blockFirst(Duration.ofSeconds(20)));
    var none = machine.onEvent(trigger(Arrived, Visitor), UUID.randomUUID(), null);
    assertThrows(NullPointerException.class, () -> none.blockFirst(Duration.ofSeconds(20)));
  }

  /// A worker doesn't wait for the outcome of a pending action, but lets the transition handle the rejection at once,
  /// which isn't a failure, and the delayed trigger is done with
  @Test
  public void eventRejectedInTheProcessingOfADelayedTriggerIsHandledAtOnce() throws Exception {
    String schema = UUID.randomUUID().toString();
    String correlationId = UUID.randomUUID().toString();
    Told told = new Told();
    // The outcome of the gate's action is held until it is released, so it is pending when the event is triggered
    CompletableFuture<Void> released = new CompletableFuture<>();
    StateMachine machine = withHeldOutcome(schema, correlationId, told, released);
    try {
      UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
      machine.onEvent(trigger(OpeningRequested, Gate, gateId).withCorrelationId(correlationId), "open").blockFirst(Duration.ofSeconds(20));

      UUID visitorId = machine.onEvent(trigger(ArrivalScheduled, Visitor), gateId).blockFirst(Duration.ofSeconds(20)).entityId();

      told.turnedAway().on(visitorId).get(20, TimeUnit.SECONDS);
      assertEquals(0, delayedTriggerCount(schema, visitorId));
      assertEquals(List.of(), told.failures());
      assertFalse(told.rejectedOn(visitorId).isDone());
    } finally {
      released.complete(null);
    }
  }

  /// Nor does the worker of conditional triggers wait
  @Test
  public void eventRejectedInTheProcessingOfAConditionalTriggerIsHandledAtOnce() throws Exception {
    String schema = UUID.randomUUID().toString();
    String correlationId = UUID.randomUUID().toString();
    Told told = new Told();
    CompletableFuture<Void> released = new CompletableFuture<>();
    StateMachine machine = withHeldOutcome(schema, correlationId, told, released);
    try {
      UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
      machine.onEvent(trigger(OpeningRequested, Gate, gateId).withCorrelationId(correlationId), "open").blockFirst(Duration.ofSeconds(20));

      // The gate is opening, so the condition is met, and the worker fires the trigger
      UUID visitorId = machine.onEvent(trigger(ArrivalAtSignal, Visitor), gateId).blockFirst(Duration.ofSeconds(20)).entityId();

      told.turnedAway().on(visitorId).get(20, TimeUnit.SECONDS);
      assertEquals(0, conditionalTriggerCount(schema, visitorId));
      assertEquals(List.of(), told.failures());
      assertFalse(told.rejectedOn(visitorId).isDone());
    } finally {
      released.complete(null);
    }
  }

  /// A delayed trigger whose transition triggers an event which is rejected, and doesn't handle the rejection, is
  /// deleted, without its event, as the model chose not to handle it. It is told the listener as rejected, not as a
  /// failure.
  @Test
  public void delayedTriggerWhoseTriggeredEventIsRejectedWithoutBeingHandledIsDeleted() throws Exception {
    String schema = UUID.randomUUID().toString();
    Told told = new Told();
    StateMachine machine = Init.stateMachine(schema, List.of(Gate, Visitor), Clock.systemUTC(), told);
    // The gate is shut, so it rejects the visitor passing
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    String correlationId = UUID.randomUUID().toString();

    UUID visitorId = machine.onEvent(trigger(StrollScheduled, Visitor).withCorrelationId(correlationId), gateId)
        .blockFirst(Duration.ofSeconds(20)).entityId();

    Rejection rejection = told.rejectedOn(visitorId).get(20, TimeUnit.SECONDS);
    assertEquals(new Rejection(correlationId, Visitor, Arrived, rejection.rejection()), rejection);
    assertEquals(Passed, rejection.rejection().eventType());
    assertEquals(gateId, rejection.rejection().entityId());
    assertEquals(0, delayedTriggerCount(schema, visitorId));
    assertEquals(States.Strolling, machine.onStatus(entityId(visitorId), Visitor).block());
    assertEquals(List.of(), told.failures());
  }

  /// So is a delayed trigger whose event its own entity rejects
  @Test
  public void delayedTriggerWhoseEventIsRejectedIsDeleted() throws Exception {
    String schema = UUID.randomUUID().toString();
    Told told = new Told();
    StateMachine machine = Init.stateMachine(schema, List.of(Gate, Visitor), Clock.systemUTC(), told);
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();

    UUID visitorId = machine.onEvent(trigger(LostScheduled, Visitor), gateId).blockFirst(Duration.ofSeconds(20)).entityId();

    Rejection rejection = told.rejectedOn(visitorId).get(20, TimeUnit.SECONDS);
    assertEquals(Arrived, rejection.eventType());
    assertEquals(Arrived, rejection.rejection().eventType());
    assertEquals(visitorId, rejection.rejection().entityId());
    assertEquals(0, delayedTriggerCount(schema, visitorId));
    assertEquals(States.Lost, machine.onStatus(entityId(visitorId), Visitor).block());
    assertEquals(List.of(), told.failures());
  }

  /// A conditional trigger whose transition triggers an event which is rejected, and doesn't handle the rejection, is
  /// deleted too
  @Test
  public void conditionalTriggerWhoseTriggeredEventIsRejectedWithoutBeingHandledIsDeleted() throws Exception {
    String schema = UUID.randomUUID().toString();
    String correlationId = UUID.randomUUID().toString();
    Told told = new Told();
    CompletableFuture<Void> released = new CompletableFuture<>();
    StateMachine machine = withHeldOutcome(schema, correlationId, told, released);
    try {
      UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
      // The gate is opening, so the condition is met, but it rejects the visitor passing
      machine.onEvent(trigger(OpeningRequested, Gate, gateId).withCorrelationId(correlationId), "open").blockFirst(Duration.ofSeconds(20));

      UUID visitorId = machine.onEvent(trigger(StrollAtSignal, Visitor), gateId).blockFirst(Duration.ofSeconds(20)).entityId();

      Rejection rejection = told.rejectedOn(visitorId).get(20, TimeUnit.SECONDS);
      assertEquals(Visitor, rejection.entityType());
      assertEquals(Arrived, rejection.eventType());
      assertEquals(Passed, rejection.rejection().eventType());
      assertEquals(0, conditionalTriggerCount(schema, visitorId));
      assertEquals(States.Strolling, machine.onStatus(entityId(visitorId), Visitor).block());
      assertEquals(List.of(), told.failures());
    } finally {
      released.complete(null);
    }
  }

  /// So is a conditional trigger whose event its own entity rejects
  @Test
  public void conditionalTriggerWhoseEventIsRejectedIsDeleted() throws Exception {
    String schema = UUID.randomUUID().toString();
    String correlationId = UUID.randomUUID().toString();
    Told told = new Told();
    CompletableFuture<Void> released = new CompletableFuture<>();
    StateMachine machine = withHeldOutcome(schema, correlationId, told, released);
    try {
      UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
      machine.onEvent(trigger(OpeningRequested, Gate, gateId).withCorrelationId(correlationId), "open").blockFirst(Duration.ofSeconds(20));

      UUID visitorId = machine.onEvent(trigger(LostAtSignal, Visitor), gateId).blockFirst(Duration.ofSeconds(20)).entityId();

      Rejection rejection = told.rejectedOn(visitorId).get(20, TimeUnit.SECONDS);
      assertEquals(Arrived, rejection.eventType());
      assertEquals(Arrived, rejection.rejection().eventType());
      assertEquals(0, conditionalTriggerCount(schema, visitorId));
      assertEquals(States.Lost, machine.onStatus(entityId(visitorId), Visitor).block());
      assertEquals(List.of(), told.failures());
    } finally {
      released.complete(null);
    }
  }

  /// A state machine of the gate and the visitor whose outcome of the opening of the correlation id is held until it
  /// is released
  private static StateMachine withHeldOutcome(String schema, String correlationId, Listener listener, CompletableFuture<Void> released) {
    return Init.stateMachine(
        schema,
        List.of(Gate, Visitor),
        Init.client(),
        Clock.systemUTC(),
        listener,
        keys -> keys.contains(correlationId + "-" + Opened.id()) ? Mono.fromFuture(released) : Mono.empty()
    );
  }

  /// The action whose outcome triggers the event rejected is the one the gate's last event ran, but its outcome is the
  /// one processed, so it isn't waited for: the gate's log is read once for the outcome, which fails at once, and not
  /// again and again for 10 s. The failure isn't told anyone, so the test waits, for longer than the first retries take.
  @Test
  public void eventRejectedInTheProcessingOfTheOutcomeOfThePendingActionIsNotTriedAgain() throws Exception {
    Reads reads = new Reads();
    StateMachine machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(Gate, ConfusedKeeper),
        reads.counting(Init.client()),
        Clock.systemUTC(),
        new Logger("Test"),
        _ -> Mono.empty()
    );
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    int readsBefore = reads.of(gateId);

    machine.onEvent(trigger(ConfusedKeeperCalled, Gate, gateId), null).blockFirst(Duration.ofSeconds(20));
    Thread.sleep(2500);

    // Once for the event given, and once for the event the outcome triggers
    assertEquals(readsBefore + 2, reads.of(gateId));
  }

  /// An entity whose last event triggered an event running an action on another entity, whose outcome triggers its
  /// next event, waits for that action as for one of its own
  @Test
  public void eventRejectedWhileTheOutcomeOfAnActionOfAnotherEntityIsPendingIsAcceptedOnceTheOutcomeIsStored() {
    String correlationId = UUID.randomUUID().toString();
    Stored opened = new Stored(correlationId, Opened.name());
    Reads reads = new Reads();
    // The outcome of the keeper's action is held until it is released, once it has been calculated
    CompletableFuture<Void> calculated = new CompletableFuture<>();
    CompletableFuture<Void> released = new CompletableFuture<>();
    StateMachine machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(Gate, Visitor),
        reads.counting(Init.client()),
        Clock.systemUTC(),
        opened,
        keys -> {
          if (!keys.contains(correlationId + "-" + KeeperAnswered.id()))
            return Mono.empty();
          calculated.complete(null);
          return Mono.fromFuture(released);
        }
    );
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    machine.onEvent(trigger(KeeperCalled, Gate, gateId).withCorrelationId(correlationId)).blockFirst(Duration.ofSeconds(20));
    // The keeper's outcome triggers Opened on the gate, so its calculation reads the gate's log, which is stored, and
    // therefore read from the database by a later transaction of the session. It runs once KeeperCalled is stored, so
    // the reads are counted from when it has been calculated, after which only the visitor reads the gate's log.
    calculated.orTimeout(20, TimeUnit.SECONDS).join();
    int readsBefore = reads.of(gateId);
    // The first read for the visitor finds the gate opening, so the event is rejected. The second one, the first
    // retry, releases the outcome of the keeper's action, which stores Opened without reading the gate's log again,
    // and reads the log once the gate is opened.
    reads.onRead().put(gateId, count -> {
      if (count == readsBefore + 2) {
        released.complete(null);
        opened.stored().orTimeout(20, TimeUnit.SECONDS).join();
      }
    });

    try {
      Event<?> arrived = machine.onEvent(trigger(Arrived, Visitor), gateId).blockFirst(Duration.ofSeconds(20));

      assertEquals(gateId, arrived.getUnmarshalledData());
      // Read twice for the visitor
      assertEquals(readsBefore + 2, reads.of(gateId));
    } finally {
      released.complete(null);
    }
  }

  /// An action of another entity whose outcome triggers nothing on the gate can't change the gate's state, so an event
  /// the gate rejects isn't tried again while it is pending
  @Test
  public void eventRejectedWhileTheOutcomeOfAnActionOfAnotherEntityWhichTriggersNothingBackIsPendingIsNotTriedAgain() {
    String correlationId = UUID.randomUUID().toString();
    Reads reads = new Reads();
    CompletableFuture<Void> released = new CompletableFuture<>();
    StateMachine machine = Init.stateMachine(
        UUID.randomUUID().toString(),
        List.of(Gate, Visitor),
        reads.counting(Init.client()),
        Clock.systemUTC(),
        new Logger("Test"),
        keys -> keys.contains(correlationId + "-" + BystanderAnswered.id()) ? Mono.fromFuture(released) : Mono.empty()
    );
    UUID gateId = machine.onEvent(trigger(Installed, Gate)).blockFirst(Duration.ofSeconds(20)).entityId();
    machine.onEvent(trigger(BystanderCalled, Gate, gateId).withCorrelationId(correlationId)).blockFirst(Duration.ofSeconds(20));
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

  private static int conditionalTriggerCount(String schema, UUID entityId) {
    return Init.client().sql("SELECT CAST(COUNT(*) AS INT) AS N FROM \"" + schema + "\".\"ConditionalTrigger\" WHERE EntityId=:entityId")
        .name("Test.ConditionalTriggers")
        .bind("entityId", entityId)
        .map(row -> row.get("N", Integer.class))
        .one()
        .block();
  }

  private static int delayedTriggerCount(String schema, UUID entityId) {
    return Init.client().sql("SELECT CAST(COUNT(*) AS INT) AS N FROM \"" + schema + "\".\"DelayedTrigger\" WHERE EntityId=:entityId")
        .name("Test.DelayedTriggers")
        .bind("entityId", entityId)
        .map(row -> row.get("N", Integer.class))
        .one()
        .block();
  }

  /// The system clock, moved forward by the test
  static final class MovableClock extends Clock {

    private volatile Duration offset = Duration.ZERO;

    void move(Duration by) {
      offset = offset.plus(by);
    }

    @Override public ZoneId getZone() {return ZoneOffset.UTC;}
    @Override public Clock withZone(ZoneId zone) {throw new UnsupportedOperationException();}
    @Override public Instant instant() {return Instant.now().plus(offset);}

  }

}
