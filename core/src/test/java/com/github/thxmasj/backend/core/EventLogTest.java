package com.github.thxmasj.backend.core;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.github.thxmasj.backend.core.EventType.Rollback.Data;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

public class EventLogTest {

  @Test
  public void whenOneEventInLogEffectiveEventsAreSameAsEvents() {
    List<Event<?>> events = List.of(
      new Event<>(randomUUID(), 1, EventType.of("Test", randomUUID()), Clock.systemUTC())
    );
    EventLog log = new EventLog(null, null, events);
    assertEquals(events, log.effectiveEvents());
  }

  @Test
  public void whenTwoEventsInLogEffectiveEventsAreSameAsEvents() {
    List<Event<?>> events = List.of(
        new Event<>(randomUUID(), 1, EventType.of("Test1", randomUUID()), Clock.systemUTC()),
        new Event<>(randomUUID(), 2, EventType.of("Test2", randomUUID()), Clock.systemUTC())
    );
    EventLog log = new EventLog(null, null, events);
    assertEquals(events, log.effectiveEvents());
  }

  @Test
  public void whenTwoEventsAndRollbackInLogEffectiveEventsAreNone() {
    List<Event<?>> events = List.of(
        new Event<>(randomUUID(), 1, EventType.of("Test1", randomUUID()), Clock.systemUTC()),
        new Event<>(randomUUID(), 2, EventType.of("Test2", randomUUID()), Clock.systemUTC()),
        new Event<>(randomUUID(), 3, BuiltinEventTypes.EventsRolledBack, Clock.systemUTC(), new Data(0, "testing"))
        //new Event.Rollback(3, 0, "testing", Clock.systemUTC())
    );
    EventLog log = new EventLog(null, null, events);
    assertEquals(List.of(), log.effectiveEvents());
  }

  /// A later rollback works on the effective events, so it doesn't restore the events an earlier one rolled back, even
  /// if it rolls back to an event after that one
  @Test
  public void aRollbackDoesNotRestoreTheEventsAnEarlierRollbackRolledBack() {
    var type = EventType.of("Test", randomUUID());
    List<Event<?>> events = List.of(
        new Event<>(randomUUID(), 1, type, Clock.systemUTC()),
        new Event<>(randomUUID(), 2, type, Clock.systemUTC()),
        new Event<>(randomUUID(), 3, type, Clock.systemUTC()),
        new Event<>(randomUUID(), 4, BuiltinEventTypes.EventsRolledBack, Clock.systemUTC(), new Data(1, "testing")),
        new Event<>(randomUUID(), 5, type, Clock.systemUTC()),
        new Event<>(randomUUID(), 6, type, Clock.systemUTC()),
        new Event<>(randomUUID(), 7, BuiltinEventTypes.EventsRolledBack, Clock.systemUTC(), new Data(3, "testing"))
    );
    EventLog log = new EventLog(null, null, events);
    assertEquals(List.of(1), log.effectiveEvents().stream().map(Event::eventNumber).toList());
  }

  /// A negative number rolls back as many events before the rollback, effective or not
  @Test
  public void aNegativeNumberRollsBackFromTheEventBeforeTheRollback() {
    var type = EventType.of("Test", randomUUID());
    List<Event<?>> events = List.of(
        new Event<>(randomUUID(), 1, type, Clock.systemUTC()),
        new Event<>(randomUUID(), 2, type, Clock.systemUTC()),
        new Event<>(randomUUID(), 3, type, Clock.systemUTC()),
        new Event<>(randomUUID(), 4, BuiltinEventTypes.EventsRolledBack, Clock.systemUTC(), new Data(-1, "testing"))
    );
    EventLog log = new EventLog(null, null, events);
    assertEquals(List.of(1, 2), log.effectiveEvents().stream().map(Event::eventNumber).toList());
  }

  @Test
  public void eventLogPreservesEntityType() {
    EntityType entityType = EntityType.of("TestType", randomUUID(), Map::of);
    UUID entityId = randomUUID();
    List<Event<?>> events = List.of(
        new Event<>(entityId, 1, EventType.of("Test1", randomUUID()), Clock.systemUTC())
    );
    EventLog log = new EventLog(entityType, entityId, events);
    assertEquals(entityType, log.entityType());
    assertEquals(entityId, log.entityId());
    assertEquals(events, log.events());
  }

  record Assigned(String number) {}

  private static final EventType<Assigned, Assigned> NumberAssigned = EventType.of("Number assigned", randomUUID(), DataType.json(Assigned.class));

  /// An event stored with no data, e.g. of a transition recording nothing, is read as null, not failing
  @Test
  public void anEventStoredWithoutDataIsReadAsNull() {
    var clock = Clock.systemUTC();
    UUID entityId = randomUUID();
    List<Event<?>> events = List.of(
        new Event<>(entityId, 1, NumberAssigned, LocalDateTime.now(clock), clock, null),
        new Event<>(entityId, 2, NumberAssigned, LocalDateTime.now(clock), clock, DataType.json(Assigned.class).marshal(new Assigned("7")))
    );
    EventLog log = new EventLog(null, entityId, events);
    assertEquals(Arrays.asList(null, new Assigned("7")), log.all(NumberAssigned));
    assertEquals(new Assigned("7"), log.last(NumberAssigned));
    assertEquals(2, log.count(NumberAssigned));
  }

  /// The data of an event of the transaction is read as the transaction made it, not marshalled and unmarshalled again
  @Test
  public void theDataOfAnEventOfTheTransactionIsReadAsItIs() {
    var data = new Assigned("8");
    List<Event<?>> events = List.of(new Event<>(randomUUID(), 1, NumberAssigned, Clock.systemUTC(), data));
    EventLog log = new EventLog(null, null, events);
    assertSame(data, log.last(NumberAssigned));
    assertSame(data, log.all(NumberAssigned).getFirst());
    assertSame(data, log.oneIfExists(NumberAssigned).orElseThrow());
  }

}
