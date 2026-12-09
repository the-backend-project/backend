package com.github.thxmasj.backend.core.test;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.EventTrigger.trigger;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.IndexEntityType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.core.database.Parameter;
import com.github.thxmasj.backend.core.database.Row;
import com.github.thxmasj.backend.core.internal.database.ConditionalTriggers;
import com.github.thxmasj.backend.core.internal.database.EventsByEntityId;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Tag("database")
public class ConditionalTriggerTest {

  enum OrderStates implements State {Created, Shipped, Cancelled}

  enum BatchStates implements State {Open, Waiting, Closed}

  enum CheckStates implements State {Done}

  static EntityType Order = EntityType.of("Order", UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b01"), ConditionalTriggerTest::orderTransitions);
  static EntityType Batch = EntityType.of("Batch", UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b02"), ConditionalTriggerTest::batchTransitions);
  /// A check of a batch, which is not stored, so it is an entity of the session only. Its conditional trigger is on the
  /// batch, which is stored, and must be deleted as it fires.
  static EntityType.NotStored Check = EntityType.notStored("Check", UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b10"), ConditionalTriggerTest::checkTransitions);
  static EventType<UUID, UUID> orderReferenced = IndexEntityType.referenceEventType(
      "Order referenced",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b03")
  );
  static IndexEntityType Index = IndexEntityType.of(
      "Index",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b04"),
      orderReferenced
  );

  static EventType<UUID, UUID> OrderCreated = EventType.of(
      "Order created",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b05"),
      DataType.uuid()
  );
  static EventType<Void, Void> OrderShipped = EventType.of(
      "Order shipped",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b06")
  );
  static EventType<Void, Void> OrderCancelled = EventType.of(
      "Order cancelled",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b0b")
  );
  static EventType<UUID, UUID> BatchCloseRequestedWhenShippedOrCancelled = EventType.of(
      "Batch close requested when shipped or cancelled",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b0c"),
      DataType.uuid()
  );
  static EventType<Void, Void> BatchOpened = EventType.of(
      "Batch opened",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b07")
  );
  static EventType<UUID, UUID> BatchCloseRequestedWhenShipped = EventType.of(
      "Batch close requested when shipped",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b08"),
      DataType.uuid()
  );
  static EventType<UUID, UUID> SessionBatchCloseRequestedWhenShipped = EventType.of(
      "Session batch close requested when shipped",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b0a"),
      DataType.uuid()
  );
  static EventType<Void, Void> BatchClosed = EventType.of(
      "Batch closed",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b09")
  );

  static EventType<UUID, UUID> BatchCheckRequestedWhenShipped = EventType.of(
      "Batch check requested when shipped",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b0d"),
      DataType.uuid()
  );
  static EventType<Void, Void> BatchNoted = EventType.of(
      "Batch noted",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b0f")
  );
  /// Not stored, so its conditional trigger is deleted by a change of its own when it fires, also as its transition
  /// stores another event on the batch
  static EventType.NotStored<Void, Void> BatchChecked = EventType.notStored(
      "Batch checked",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b0e")
  );

  static EventType<UUID, UUID> CheckRequestedWhenShipped = EventType.of(
      "Check requested when shipped",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b11"),
      DataType.uuid()
  );
  /// Its data is the id of the batch checked
  static EventType<UUID, UUID> CheckRun = EventType.of(
      "Check run",
      UUID.fromString("c1a8a3e0-0f0b-4b0e-9b0e-2f6d1f1c2b12"),
      DataType.uuid()
  );

  private String schema;
  private EventsByEntityId eventsByEntityId;
  private ConditionalTriggers conditionalTriggers;

  private StateMachine stateMachine(String schema) {
    storage(schema);
    return Init.stateMachine(schema, entityTypes());
  }

  private void storage(String schema) {
    this.schema = schema;
    var storage = Init.storage(schema, entityTypes());
    eventsByEntityId = storage.eventsByEntityId();
    conditionalTriggers = storage.conditionalTriggers();
  }

  private static List<EntityType> entityTypes() {
    return List.of(Order, Batch, Index, Check);
  }

  private static Map<State, List<TransitionModel<?, ?>>> orderTransitions() {
    return Map.<State, List<TransitionModel<?, ?>>>of(
        Begin, List.of(
            onEvent(OrderCreated).to(OrderStates.Created)
                .assemble(c -> tuple(c.input(), c.entityId()))
                .trigger(orderReferenced).with(t -> t.t1()).on(Index).identifiedBy(t -> newEntityId(t.t2()))
                .output(d -> d.t1().t1())
        ),
        OrderStates.Created, List.of(
            onEvent(OrderShipped).to(OrderStates.Shipped).output(),
            onEvent(OrderCancelled).to(OrderStates.Cancelled).output()
        ),
        OrderStates.Shipped, List.of(),
        OrderStates.Cancelled, List.of()
    );
  }

  private static Map<State, List<TransitionModel<?, ?>>> batchTransitions() {
    return Map.<State, List<TransitionModel<?, ?>>>of(
        Begin, List.of(onEvent(BatchOpened).to(BatchStates.Open).output()),
        BatchStates.Open, List.of(
            onEvent(BatchCloseRequestedWhenShipped).to(BatchStates.Waiting)
                .assemble(c -> tuple(c.input(), c.log().entityId()))
                .trigger(BatchClosed)
                .when(orderReferenced, t -> t.t1())
                .is(OrderShipped)
                .with(_ -> null)
                .on(Batch)
                .identifiedBy(t -> entityId((UUID) t.t2()))
                .output(d -> d.t1()),
            onEvent(BatchCheckRequestedWhenShipped).toSelf()
                .assemble(c -> c.input())
                .trigger(BatchChecked)
                .when(orderReferenced, t -> t)
                .is(OrderShipped)
                .with(_ -> null)
                .on(Batch)
                .identifiedBy(entityIdFromSession())
                .output(d -> d),
            onEvent(BatchChecked).toSelf()
                .trigger(BatchNoted).on(Batch).identifiedBy(entityIdFromSession())
                .output(),
            onEvent(BatchNoted).toSelf().output(),
            onEvent(CheckRequestedWhenShipped).toSelf()
                .assemble(c -> tuple(c.input(), c.log().entityId()))
                .trigger(CheckRun)
                .when(orderReferenced, t -> t.t1())
                .is(OrderShipped)
                .with(t -> t.t2())
                .on(Check)
                .identifiedBy(EntitySelector.newEntityId())
                .output(d -> d.t1()),
            onEvent(SessionBatchCloseRequestedWhenShipped).to(BatchStates.Waiting)
                .assemble(c -> c.input())
                .trigger(BatchClosed)
                .when(orderReferenced, t -> t)
                .is(OrderShipped)
                .with(_ -> null)
                .on(Batch)
                .identifiedBy(entityIdFromSession())
                .output(d -> d),
            onEvent(BatchCloseRequestedWhenShippedOrCancelled).to(BatchStates.Waiting)
                .assemble(c -> c.input())
                .trigger(BatchClosed)
                .when(orderReferenced, t -> t)
                .is(OrderShipped, OrderCancelled)
                .with(_ -> null)
                .on(Batch)
                .identifiedBy(entityIdFromSession())
                .output(d -> d)
        ),
        BatchStates.Waiting, List.of(onEvent(BatchClosed).to(BatchStates.Closed).output()),
        BatchStates.Closed, List.of()
    );
  }


  private static Map<State, List<TransitionModel<?, ?>>> checkTransitions() {
    return Map.<State, List<TransitionModel<?, ?>>>of(
        Begin, List.of(
            onEvent(CheckRun).to(CheckStates.Done)
                .assemble(c -> c.input())
                .trigger(BatchNoted).with(_ -> null).on(Batch).identifiedBy(batchId -> entityId(batchId))
                .output(d -> d.t1())
        ),
        CheckStates.Done, List.of()
    );
  }

  private EventLog batchLog(UUID batchId) {
    return eventsByEntityId.execute(
        Batch,
        List.of(BatchOpened, CheckRequestedWhenShipped, BatchCloseRequestedWhenShipped, SessionBatchCloseRequestedWhenShipped, BatchCloseRequestedWhenShippedOrCancelled, BatchCheckRequestedWhenShipped, BatchNoted, BatchClosed),
        batchId
    ).block();
  }

  private int batchEventCount(StateMachine machine, UUID batchId) {
    return batchLog(batchId).events().size();
  }

  private void awaitBatchEvents(StateMachine machine, UUID batchId, int expected) throws InterruptedException {
    long deadline = System.currentTimeMillis() + Duration.ofSeconds(10).toMillis();
    while (System.currentTimeMillis() < deadline && batchEventCount(machine, batchId) < expected) Thread.sleep(200);
  }

  /// The waiting conditional triggers whose condition is met, which are the ones the worker fires as it polls. None
  /// means that nothing fires, which the tests check like this rather than by waiting for the worker to poll.
  private long metConditionalTriggerCount() {
    return conditionalTriggers.execute(100).count().block();
  }

  private int conditionalTriggerCount() {
    return Init.client().sql("SELECT CAST(COUNT(*) AS INT) AS N FROM \"" + schema + "\".\"ConditionalTrigger\"")
        .name("Test.ConditionalTriggers")
        .map(row -> row.get("N", Integer.class))
        .one()
        .block();
  }

  /// A conditional trigger which fires an event not stored is deleted as it fires, rather than firing again
  @Test
  public void conditionalTriggerFiringAnEventNotStoredIsDeleted() throws Exception {
    var machine = stateMachine(UUID.randomUUID().toString());
    UUID key = UUID.randomUUID();
    var order = machine.onEvent(trigger(OrderCreated, Order), key).blockFirst();
    var batch = machine.onEvent(trigger(BatchOpened, Batch)).blockFirst();
    machine.onEvent(trigger(BatchCheckRequestedWhenShipped, Batch, batch.entityId()), key).blockFirst();
    assertEquals(1, conditionalTriggerCount());

    machine.onEvent(trigger(OrderShipped, Order, order.entityId())).blockFirst();
    long deadline = System.currentTimeMillis() + Duration.ofSeconds(10).toMillis();
    while (System.currentTimeMillis() < deadline && conditionalTriggerCount() > 0) Thread.sleep(200);
    assertEquals(0, conditionalTriggerCount());
    // Batch checked is not stored, but Batch noted, which it triggers, is
    awaitBatchEvents(machine, batch.entityId(), 3);
    assertEquals(3, batchEventCount(machine, batch.entityId()));
    assertEquals(0, conditionalTriggerCount());
  }

  /// A conditional trigger which another transaction fires first, e.g. of another instance which picked it too, is
  /// taken once: the transaction finding it gone when stored fails, rather than storing the events it triggers again
  @Test
  public void conditionalTriggerFiredByAnotherTransactionFirstIsTakenOnce() throws Exception {
    storage(UUID.randomUUID().toString());
    var polls = new AtomicInteger();
    var pollsAtDeletion = new AtomicInteger(-1);
    // Deletes the trigger just before the transaction it fired is stored, as the other transaction would
    var machine = Init.stateMachine(schema, entityTypes(), countingPolls(Init.client(), polls), java.time.Clock.systemUTC(), new com.github.thxmasj.backend.core.JsonLinesListener(_ -> {}, java.time.Clock.systemUTC()), keys ->
        keys.stream().anyMatch(key -> key.endsWith(BatchChecked.id().toString())) ?
            Init.client().sql("DELETE FROM \"" + schema + "\".\"ConditionalTrigger\"").name("Test.DeleteConditionalTriggers").update()
                .doOnSuccess(_ -> pollsAtDeletion.set(polls.get()))
                .then() :
            reactor.core.publisher.Mono.empty()
    );
    UUID key = UUID.randomUUID();
    var order = machine.onEvent(trigger(OrderCreated, Order), key).blockFirst();
    var batch = machine.onEvent(trigger(BatchOpened, Batch)).blockFirst();
    machine.onEvent(trigger(BatchCheckRequestedWhenShipped, Batch, batch.entityId()), key).blockFirst();
    assertEquals(1, conditionalTriggerCount());

    machine.onEvent(trigger(OrderShipped, Order, order.entityId())).blockFirst();
    // The worker polls again once it is done with the transaction which found the trigger gone
    long deadline = System.currentTimeMillis() + Duration.ofSeconds(10).toMillis();
    while (System.currentTimeMillis() < deadline && (pollsAtDeletion.get() < 0 || polls.get() <= pollsAtDeletion.get()))
      Thread.sleep(50);
    assertTrue(pollsAtDeletion.get() >= 0 && polls.get() > pollsAtDeletion.get());
    assertEquals(0, conditionalTriggerCount());
    // Batch noted, which the fired Batch checked triggers, is not stored, as the transaction failed
    assertEquals(2, batchEventCount(machine, batch.entityId()));
  }

  /// A conditional trigger on an entity of the session only, as its entity type is not stored, is deleted as it fires,
  /// rather than firing again
  @Test
  public void conditionalTriggerOnAnEntityOfTheSessionOnlyIsDeleted() throws Exception {
    var machine = stateMachine(UUID.randomUUID().toString());
    UUID key = UUID.randomUUID();
    var order = machine.onEvent(trigger(OrderCreated, Order), key).blockFirst();
    var batch = machine.onEvent(trigger(BatchOpened, Batch)).blockFirst();
    machine.onEvent(trigger(CheckRequestedWhenShipped, Batch, batch.entityId()), key).blockFirst();
    assertEquals(1, conditionalTriggerCount());

    machine.onEvent(trigger(OrderShipped, Order, order.entityId())).blockFirst();
    // The check notes the batch once, which is stored
    awaitBatchEvents(machine, batch.entityId(), 3);
    assertEquals(0, conditionalTriggerCount());
    assertEquals(3, batchEventCount(machine, batch.entityId()));
  }

  /// The worker firing the conditional triggers whose conditions are met runs only in the instances which haven't
  /// disabled it
  @Test
  public void waitingEventIsFiredByAnInstanceRunningTheWorkerOnly() throws Exception {
    String schema = UUID.randomUUID().toString();
    storage(schema);
    UUID batchId;
    try (StateMachine requestsOnly = Init.stateMachineBuilder(schema, entityTypes())
        .disableDelayedWorker()
        .disableConditionalWorker()
        .build()) {
      UUID key = UUID.randomUUID();
      var order = requestsOnly.onEvent(trigger(OrderCreated, Order), key).blockFirst();
      assertNotNull(order);
      var batch = requestsOnly.onEvent(trigger(BatchOpened, Batch)).blockFirst();
      assertNotNull(batch);
      batchId = batch.entityId();
      requestsOnly.onEvent(trigger(BatchCloseRequestedWhenShipped, Batch, batchId), key).blockFirst();
      requestsOnly.onEvent(trigger(OrderShipped, Order, order.entityId())).blockFirst();
      assertEquals(1, metConditionalTriggerCount());
      // A worker would poll for the trigger every second
      Thread.sleep(3000);
      assertEquals(2, batchEventCount(requestsOnly, batchId));
    }
    try (StateMachine conditionalOnly = StateMachine.builder(entityTypes(), Init.database(), Init.newClient(), schema)
        .disableDelayedWorker()
        .build()) {
      awaitBatchEvents(conditionalOnly, batchId, 3);
      assertEquals(BatchClosed.name(), batchLog(batchId).events().getLast().typeName());
    }
  }

  @Test
  public void waitingEventFiresWhenAllReferencedEntitiesAreInState() throws Exception {
    var machine = stateMachine(UUID.randomUUID().toString());
    UUID key = UUID.randomUUID();
    var order1 = machine.onEvent(trigger(OrderCreated, Order), key).blockFirst();
    var order2 = machine.onEvent(trigger(OrderCreated, Order), key).blockFirst();
    assertNotNull(order1);
    assertNotNull(order2);
    var batch = machine.onEvent(trigger(BatchOpened, Batch)).blockFirst();
    assertNotNull(batch);
    UUID batchId = batch.entityId();

    // Condition not met: no order is shipped, so the close event must wait
    machine.onEvent(trigger(BatchCloseRequestedWhenShipped, Batch, batchId), key).blockFirst();
    assertEquals(0, metConditionalTriggerCount());
    assertEquals(2, batchEventCount(machine, batchId));

    // Condition still not met: only one of two orders is shipped
    machine.onEvent(trigger(OrderShipped, Order, order1.entityId())).blockFirst();
    assertEquals(0, metConditionalTriggerCount());
    assertEquals(2, batchEventCount(machine, batchId));

    // Condition met: the waiting event fires within about a second
    machine.onEvent(trigger(OrderShipped, Order, order2.entityId())).blockFirst();
    awaitBatchEvents(machine, batchId, 3);
    var log = batchLog(batchId);
    assertEquals(3, log.events().size());
    assertEquals(BatchClosed.name(), log.events().getLast().typeName());

    // The row was deleted with the fired event's change, so it is not fired again
    assertEquals(0, conditionalTriggerCount());
    assertEquals(3, batchEventCount(machine, batchId));
  }

  @Test
  public void sessionIdentifiedTargetWaitsAndFiresWhenConditionIsMet() throws Exception {
    var machine = stateMachine(UUID.randomUUID().toString());
    UUID key = UUID.randomUUID();
    var order = machine.onEvent(trigger(OrderCreated, Order), key).blockFirst();
    assertNotNull(order);
    var batch = machine.onEvent(trigger(BatchOpened, Batch)).blockFirst();
    assertNotNull(batch);
    UUID batchId = batch.entityId();

    // Condition not met: the order is not shipped, so the close event waits
    machine.onEvent(trigger(SessionBatchCloseRequestedWhenShipped, Batch, batchId), key).blockFirst();
    assertEquals(0, metConditionalTriggerCount());
    assertEquals(2, batchEventCount(machine, batchId));

    // Condition met: the event fires on the session's own entity
    machine.onEvent(trigger(OrderShipped, Order, order.entityId())).blockFirst();
    awaitBatchEvents(machine, batchId, 3);
    var log = batchLog(batchId);
    assertEquals(3, log.events().size());
    assertEquals(BatchClosed.name(), log.events().getLast().typeName());

    // Not fired again, as the row was deleted with the fired event's change
    assertEquals(0, conditionalTriggerCount());
    assertEquals(3, batchEventCount(machine, batchId));
  }

  @Test
  public void waitingEventFiresWhenAllReferencedEntitiesAreInOneOfTheStates() throws Exception {
    var machine = stateMachine(UUID.randomUUID().toString());
    UUID key = UUID.randomUUID();
    var order1 = machine.onEvent(trigger(OrderCreated, Order), key).blockFirst();
    var order2 = machine.onEvent(trigger(OrderCreated, Order), key).blockFirst();
    assertNotNull(order1);
    assertNotNull(order2);
    var batch = machine.onEvent(trigger(BatchOpened, Batch)).blockFirst();
    assertNotNull(batch);
    UUID batchId = batch.entityId();

    // Condition not met: one order is cancelled, the other is neither shipped nor cancelled
    machine.onEvent(trigger(OrderCancelled, Order, order1.entityId())).blockFirst();
    machine.onEvent(trigger(BatchCloseRequestedWhenShippedOrCancelled, Batch, batchId), key).blockFirst();
    assertEquals(0, metConditionalTriggerCount());
    assertEquals(2, batchEventCount(machine, batchId));

    // Condition met: one order is cancelled and the other is shipped
    machine.onEvent(trigger(OrderShipped, Order, order2.entityId())).blockFirst();
    awaitBatchEvents(machine, batchId, 3);
    var log = batchLog(batchId);
    assertEquals(3, log.events().size());
    assertEquals(BatchClosed.name(), log.events().getLast().typeName());
  }

  @Test
  public void sessionIdentifiedTargetFiresWhenConditionIsAlreadyMet() throws Exception {
    var machine = stateMachine(UUID.randomUUID().toString());
    UUID key = UUID.randomUUID();
    var order = machine.onEvent(trigger(OrderCreated, Order), key).blockFirst();
    assertNotNull(order);
    machine.onEvent(trigger(OrderShipped, Order, order.entityId())).blockFirst();
    var batch = machine.onEvent(trigger(BatchOpened, Batch)).blockFirst();
    assertNotNull(batch);
    UUID batchId = batch.entityId();

    machine.onEvent(trigger(SessionBatchCloseRequestedWhenShipped, Batch, batchId), key).blockFirst();

    awaitBatchEvents(machine, batchId, 3);
    assertTrue(batchEventCount(machine, batchId) >= 3);
  }

  @Test
  public void eventFiresWhenConditionIsAlreadyMet() throws Exception {
    var machine = stateMachine(UUID.randomUUID().toString());
    UUID key = UUID.randomUUID();
    var order = machine.onEvent(trigger(OrderCreated, Order), key).blockFirst();
    assertNotNull(order);
    machine.onEvent(trigger(OrderShipped, Order, order.entityId())).blockFirst();
    var batch = machine.onEvent(trigger(BatchOpened, Batch)).blockFirst();
    assertNotNull(batch);
    UUID batchId = batch.entityId();

    machine.onEvent(trigger(BatchCloseRequestedWhenShipped, Batch, batchId), key).blockFirst();

    awaitBatchEvents(machine, batchId, 3);
    assertTrue(batchEventCount(machine, batchId) >= 3);
  }

  /// A client which counts the polls of the conditional trigger worker, the queries for the triggers whose condition
  /// is met. The worker polls again only once it is done with the triggers it found.
  private static DatabaseClient countingPolls(DatabaseClient client, AtomicInteger polls) {
    return new DatabaseClient() {
      @Override
      public <T> Mono<T> one(String name, String sql, Map<String, Parameter<?>> parameters, Function<Row, T> rowMapper) {
        return client.one(name, sql, parameters, rowMapper);
      }

      @Override
      public <T> Flux<T> all(String name, String sql, Map<String, Parameter<?>> parameters, Function<Row, T> rowMapper) {
        if (name.equals("ConditionalTriggers"))
          return Flux.defer(() -> {
            polls.incrementAndGet();
            return client.all(name, sql, parameters, rowMapper);
          });
        return client.all(name, sql, parameters, rowMapper);
      }

      @Override
      public Mono<Integer> update(String name, String sql, Map<String, Parameter<?>> parameters) {
        return client.update(name, sql, parameters);
      }
    };
  }

}
