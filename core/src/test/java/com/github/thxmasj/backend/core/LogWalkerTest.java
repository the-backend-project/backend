package com.github.thxmasj.backend.core;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.thxmasj.backend.core.EventType.Rollback.Data;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

  private static List<Integer> numbers(List<LogWalker.Step> steps) {
    return steps.stream().map(step -> step.event().eventNumber()).toList();
  }

  /// The path of an event chosen by a choice runs from the transition of the state to the alternative which stored it
  @Test
  void theEventOfAChoiceTakesThePathThroughTheChoice() {
    var walk = new LogWalker(Letter).walk(log(Opened));
    var step = walk.steps().getFirst();
    assertEquals(List.of(Requested, Opened), step.path().stream().map(TransitionModel::eventType).toList());
    assertSame(Begin, step.from());
    assertSame(States.Opened, step.to());
  }

  /// A rollback takes the entity back to its state after the last event it keeps, from which the next event is taken
  @Test
  void anEventAfterARollbackIsTakenFromTheStateRolledBackTo() {
    var log = log(Opened, Sent, Closed, 1, Sent);
    var walk = new LogWalker(Letter).walk(log);
    var rollback = walk.step(4).orElseThrow();
    assertSame(States.Closed, rollback.from());
    assertSame(States.Opened, rollback.to());
    assertEquals(List.of(3, 2), numbers(rollback.rolledBack()));
    var sentAgain = walk.step(5).orElseThrow();
    assertSame(States.Opened, sentAgain.from());
    assertSame(Sent, sentAgain.transition().eventType());
    assertEquals(List.of(1, 5), numbers(walk.effective()));
    var effective = new LogWalker(Letter).effective(log);
    assertEquals(List.of(1, 5), numbers(effective));
    assertSame(States.Opened, effective.getLast().from());
    assertSame(States.Sent, LogWalker.state(effective));
  }

  /// A rollback works on the effective events, so a rollback to an event after an earlier rollback doesn't restore the
  /// events that one rolled back
  @Test
  void aRollbackDoesNotRestoreTheEventsAnEarlierRollbackRolledBack() {
    var log = log(Opened, Sent, Closed, 1, Sent, Closed, 3);
    var walk = new LogWalker(Letter).walk(log);
    assertEquals(List.of(1), numbers(walk.effective()));
    assertEquals(List.of(6, 5), numbers(walk.step(7).orElseThrow().rolledBack()));
    assertSame(States.Opened, walk.step(7).orElseThrow().to());
    assertEquals(List.of(1), numbers(new LogWalker(Letter).effective(log)));
  }

  /// The events a rollback would roll back are the effective ones after the event rolled back to, by their numbers, also
  /// after an earlier rollback, which left fewer effective events than events
  @Test
  void theEventsARollbackWouldRollBackAreFoundByTheirNumbersAfterAnEarlierRollback() {
    var effective = new LogWalker(Letter).effective(log(Opened, Sent, 1, Sent, Closed));
    assertEquals(List.of(5), numbers(LogWalker.rollingBack(effective, 4)));
    assertEquals(List.of(5, 4), numbers(LogWalker.rollingBack(effective, 1)));
    assertEquals(List.of(5, 4, 1), numbers(LogWalker.rollingBack(effective, 0)));
  }

  /// The state of an entity is found from its effective events alone, so an event rolled back needs no transition, e.g.
  /// one of an earlier version of the application, which the current one doesn't have
  @Test
  void anEventRolledBackNeedsNoTransitionForTheCurrentState() {
    var log = log(Opened, Closed, 1, Sent);
    var traverser = new Traverser(Letter);
    assertSame(States.Sent, traverser.currentState(log));
    assertSame(States.Sent, traverser.accept(log, Closed).t1());
    assertThrows(IllegalStateException.class, () -> new LogWalker(Letter).walk(log));
  }

  @Test
  void anEventWithoutATransitionFromItsStateIsRefused() {
    var e = assertThrows(IllegalStateException.class, () -> new LogWalker(Letter).walk(log(Opened, Closed)));
    assertEquals("No transition of Letter from Opened for logged event Closed (available: Sent)", e.getMessage());
  }
}
