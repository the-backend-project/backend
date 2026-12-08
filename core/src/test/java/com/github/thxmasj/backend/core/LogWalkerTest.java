package com.github.thxmasj.backend.core;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.EventType.Rollback.Data;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LogWalkerTest {

  enum States implements State {Opened, Sent, Closed}

  static final EventType<Void, Void> Requested = EventType.of("Requested", UUID.randomUUID());
  static final EventType<Void, Void> Opened = EventType.of("Opened", UUID.randomUUID());
  static final EventType<Void, Void> Sent = EventType.of("Sent", UUID.randomUUID());
  static final EventType<Void, Void> Closed = EventType.of("Closed", UUID.randomUUID());

  static final EntityType Letter = EntityType.of("Letter", UUID.randomUUID(), () -> Map.of(
      Begin, List.<TransitionModel<?, ?>>of(
          onEvent(Requested).to(States.Opened)
              .assembleInput()
              .when(_ -> false).then(onEvent(Closed).to(States.Closed).output())
              .otherwise(onEvent(Opened).to(States.Opened).output())
      ),
      States.Opened, List.<TransitionModel<?, ?>>of(onEvent(Sent).to(States.Sent).output()),
      States.Sent, List.<TransitionModel<?, ?>>of(onEvent(Closed).to(States.Closed).output()),
      States.Closed, List.of()
  ));

  private final UUID id = UUID.randomUUID();

  /// A log of the events, each an event type or the number a rollback rolls back to
  private EventLog log(Object... events) {
    var logged = new ArrayList<Event<?>>();
    for (int i = 0; i < events.length; i++) {
      int number = i + 1;
      logged.add(events[i] instanceof Integer toNumber ?
          new Event<>(id, number, BuiltinEventTypes.EventsRolledBack, Clock.systemUTC(), new Data(toNumber, "test")) :
          new Event<>(id, number, (EventType<?, ?>) events[i], Clock.systemUTC(), null));
    }
    return new EventLog(Letter, id, List.copyOf(logged));
  }

  /// The numbers of the events each rollback of the log rolled back, by the number of the rollback
  private static Map<Integer, List<Integer>> rolledBack(EventLog log) {
    var rolledBack = new TreeMap<Integer, List<Integer>>();
    new LogWalker(Letter).walk(log, (event, _, numbers) -> {
      if (!numbers.isEmpty())
        rolledBack.put(event.eventNumber(), numbers);
    });
    return rolledBack;
  }

  private static List<EventType<?, ?>> eventTypes(List<TransitionModel<?, ?>> path) {
    return path.stream().<EventType<?, ?>>map(TransitionModel::eventType).toList();
  }

  /// The path of an event chosen by a choice runs from the transition of the state to the alternative which stored it
  @Test
  void theEventOfAChoiceTakesThePathThroughTheChoice() {
    var log = log(Opened);
    var walker = new LogWalker(Letter);
    assertEquals(List.of(Requested, Opened), eventTypes(walker.path(log, 1).orElseThrow()));
    assertSame(States.Opened, walker.state(log));
    assertTrue(walker.path(log, 2).isEmpty());
  }

  /// A rollback takes the entity back to its state after the last event it keeps, from which the next event is taken
  @Test
  void anEventAfterARollbackIsTakenFromTheStateRolledBackTo() {
    var walker = new LogWalker(Letter);
    assertSame(States.Opened, walker.state(log(Opened, Sent, Closed, 1)));
    var log = log(Opened, Sent, Closed, 1, Sent);
    assertEquals(Map.of(4, List.of(3, 2)), rolledBack(log));
    assertEquals(List.of(Sent), eventTypes(walker.path(log, 5).orElseThrow()));
    assertEquals(List.of(Closed), eventTypes(walker.path(log, 3).orElseThrow()));
    assertSame(States.Sent, walker.state(log));
  }

  /// A rollback works on the effective events, so a rollback to an event after an earlier rollback doesn't restore the
  /// events that one rolled back
  @Test
  void aRollbackDoesNotRestoreTheEventsAnEarlierRollbackRolledBack() {
    var log = log(Opened, Sent, Closed, 1, Sent, Closed, 3);
    assertEquals(Map.of(4, List.of(3, 2), 7, List.of(6, 5)), rolledBack(log));
    assertSame(States.Opened, new LogWalker(Letter).state(log));
  }

  /// The events a rollback rolls back are the effective ones after the event rolled back to, by their numbers, also
  /// after an earlier rollback, which left fewer effective events than events
  @Test
  void theEventsARollbackRollsBackAreFoundByTheirNumbersAfterAnEarlierRollback() {
    assertEquals(List.of(5), rolledBack(log(Opened, Sent, 1, Sent, Closed, 4)).get(6));
    assertEquals(List.of(5, 4), rolledBack(log(Opened, Sent, 1, Sent, Closed, 1)).get(6));
    assertEquals(List.of(5, 4, 1), rolledBack(log(Opened, Sent, 1, Sent, Closed, 0)).get(6));
  }

  /// The state of an entity is found from its effective events alone, so an event rolled back needs no transition, e.g.
  /// one of an earlier version of the application, which the current one doesn't have
  @Test
  void anEventRolledBackNeedsNoTransitionForTheCurrentState() {
    var log = log(Opened, Closed, 1, Sent);
    var traverser = new Traverser(Letter);
    assertSame(States.Sent, traverser.currentState(log));
    assertSame(States.Sent, traverser.accept(log, Closed).t1());
    assertEquals(List.of(Sent), eventTypes(traverser.path(log, 4).orElseThrow()));
    assertThrows(IllegalStateException.class, () -> traverser.path(log, 2));
    assertThrows(IllegalStateException.class, () -> new LogWalker(Letter).walk(log, (_, _, _) -> {}));
  }

  @Test
  void anEventWithoutATransitionFromItsStateIsRefused() {
    var e = assertThrows(IllegalStateException.class, () -> new LogWalker(Letter).state(log(Opened, Closed)));
    assertEquals("No transition of Letter from Opened for logged event Closed (available: Sent)", e.getMessage());
  }
}
