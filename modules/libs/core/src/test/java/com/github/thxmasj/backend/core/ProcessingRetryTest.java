package com.github.thxmasj.backend.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.StateMachine.CallerDeadline;
import com.github.thxmasj.backend.core.StateMachine.RejectedEvent;
import com.github.thxmasj.backend.core.internal.database.EventAlreadyExists;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/// The processing of an event which triggered an event that was rejected but may be accepted shortly is done again
/// until its deadline, with growing delays, none past the deadline
public class ProcessingRetryTest {

  static final EventType<Void, Void> Passed = EventType.of("Passed", UUID.fromString("5d7f9b1c-3e5a-4c7e-9f1b-2a4c6e8d0f11"));
  static final EntityType Gate = EntityType.of("Gate", UUID.fromString("5d7f9b1c-3e5a-4c7e-9f1b-2a4c6e8d0f12"), java.util.Map::of);

  /// The attempts of a processing which is always rejected with a rejection which may be accepted shortly
  private static int attempts(Context context) {
    return attempts(ignored -> context);
  }

  /// The attempts, with the context made when the processing is subscribed to, right before its first attempt, so that
  /// a deadline in it isn't shortened by the time it takes to assemble the processing, such as loading the classes of
  /// Reactor the first time
  private static int attempts(Function<Context, Context> context) {
    var attempts = new AtomicInteger();
    var rejected = new RejectedEvent(Passed, new EventLog(Gate, UUID.randomUUID(), List.of()), EntityType.Begin, true);
    assertThrows(
        RejectedEvent.class,
        () -> Mono.defer(() -> {
              attempts.incrementAndGet();
              return Mono.error(rejected);
            })
            .retryWhen(StateMachine.retry())
            .contextWrite(context)
            .block(Duration.ofSeconds(20))
    );
    return attempts.get();
  }

  /// As a worker's processing, which has no deadline, as the transition handles a rejection at once, or the trigger
  /// is deleted
  @Test
  public void processingWithoutDeadlineIsNotDoneAgain() {
    assertEquals(1, attempts(Context.empty()));
  }

  /// A rejection which may be accepted shortly comes after the deadline if it passed while the attempt read the log of
  /// the entity. The processing is done again once, at once, for the transition to handle the rejection, which the
  /// attempt after the deadline does, but not more, whatever the rejection.
  @Test
  public void processingAfterItsDeadlineIsDoneAgainOnce() {
    long start = System.nanoTime();
    assertEquals(2, attempts(Context.of(StateMachine.RETRY_DEADLINE, System.nanoTime() - 1)));
    assertTrue(System.nanoTime() - start < Duration.ofMillis(200).toNanos());
  }

  /// The first delay is at least 250 ms, but no delay goes past the deadline, so the second attempt comes after it.
  /// Its rejection, which here may still be accepted shortly, is done again once, at once.
  @Test
  public void processingIsDoneAgainUntilItsDeadline() {
    assertEquals(3, attempts(ignored -> Context.of(StateMachine.RETRY_DEADLINE, System.nanoTime() + Duration.ofMillis(100).toNanos())));
  }

  /// A processing done again as another transaction stored an event first, for a caller with a timeout which is
  /// about to give up, is done again within the time it has left, not after a random delay of up to a second, so that
  /// it ends before the caller gives up (#430). It is still done again at most three times.
  @Test
  public void processingOfACallerAboutToGiveUpIsDoneAgainAfterAConflictWithinTheTimeItHasLeft() {
    var attempts = new AtomicInteger();
    var conflict = new EventAlreadyExists(new RuntimeException("Conflict"));
    long start = System.nanoTime();
    var failure = assertThrows(
        EventAlreadyExists.class,
        () -> Mono.defer(() -> {
              attempts.incrementAndGet();
              return Mono.error(conflict);
            })
            .retryWhen(StateMachine.retry())
            .contextWrite(Context.of(
                StateMachine.CALLER_DEADLINE, new CallerDeadline(start + Duration.ofMillis(300).toNanos()),
                StateMachine.RETRY_DEADLINE, start - 1
            ))
            .block(Duration.ofSeconds(20))
    );

    assertSame(conflict, failure);
    assertEquals(4, attempts.get());
    // Each delay is drawn from half the time left, so together they stay within it, not up to three seconds
    assertTrue(System.nanoTime() - start < Duration.ofMillis(600).toNanos());
  }

  /// The delay after a conflict is random, to keep conflicting processings apart, from up to a second, or from the
  /// time a caller which still waits has left before its last attempt, or from half the time it has left once that is
  /// less than a second
  @Test
  public void delayAfterAConflictIsDrawnFromTheTimeTheCallerHasLeft() {
    long now = System.nanoTime();
    long millis = Duration.ofMillis(1).toNanos();
    // No caller with a timeout, a caller waiting much longer, one which has given up, and one which has its events
    assertDelaysWithin(Duration.ofMillis(1000), () -> StateMachine.conflictDelay(null, now));
    assertDelaysWithin(Duration.ofMillis(1000), () -> StateMachine.conflictDelay(new CallerDeadline(now + 20_000 * millis), now));
    assertDelaysWithin(Duration.ofMillis(1000), () -> StateMachine.conflictDelay(new CallerDeadline(now - 1), now));
    assertDelaysWithin(Duration.ofMillis(1000), () -> StateMachine.conflictDelay(new CallerDeadline(now + 500 * millis, new AtomicBoolean(false)), now));
    // A caller waiting 1.3 s more: up to a second before its deadline
    assertDelaysWithin(Duration.ofMillis(300), () -> StateMachine.conflictDelay(new CallerDeadline(now + 1300 * millis), now));
    // A caller waiting less than a second more: up to half the time it has left
    assertDelaysWithin(Duration.ofMillis(250), () -> StateMachine.conflictDelay(new CallerDeadline(now + 500 * millis), now));
  }

  /// The delays drawn are less than the window, and spread over it, not all the same
  private static void assertDelaysWithin(Duration window, java.util.function.Supplier<Duration> delay) {
    var delays = new java.util.HashSet<Duration>();
    for (int i = 0; i < 1000; i++) {
      Duration d = delay.get();
      assertTrue(!d.isNegative() && d.compareTo(window) < 0, d + " not within " + window);
      delays.add(d);
    }
    assertTrue(delays.size() > 900, "Only " + delays.size() + " different delays");
    assertTrue(delays.stream().anyMatch(d -> d.compareTo(window.dividedBy(2)) > 0), "None in the upper half of " + window);
  }

  /// The outcome of an action is retried for 10 s, or until a second before the deadline of the caller whose event
  /// triggered the action, if that is sooner and the caller is still waiting (#430): its timeout hasn't passed, and
  /// its flux hasn't ended
  @Test
  public void outcomeIsRetriedUntilASecondBeforeTheCallersDeadlineWhileTheCallerWaits() {
    long now = System.nanoTime();
    long seconds = Duration.ofSeconds(1).toNanos();
    // No caller with a timeout, e.g. a worker's trigger, or a caller without one
    assertEquals(now + 10 * seconds, StateMachine.outcomeRetryDeadline(now, null));
    // A caller waiting longer than the retries
    assertEquals(now + 10 * seconds, StateMachine.outcomeRetryDeadline(now, new CallerDeadline(now + 20 * seconds)));
    // A caller waiting three more seconds
    assertEquals(now + 2 * seconds, StateMachine.outcomeRetryDeadline(now, new CallerDeadline(now + 3 * seconds)));
    // A caller waiting less than a second more: the rejection is handled at once
    assertEquals(now - seconds / 2, StateMachine.outcomeRetryDeadline(now, new CallerDeadline(now + seconds / 2)));
    // A caller which has given up
    assertEquals(now + 10 * seconds, StateMachine.outcomeRetryDeadline(now, new CallerDeadline(now - 1)));
    // A caller which has its events, and no longer waits, though its timeout hasn't passed
    assertEquals(now + 10 * seconds, StateMachine.outcomeRetryDeadline(now, new CallerDeadline(now + 3 * seconds, new AtomicBoolean(false))));
  }

  @Test
  public void delaysGrowFromAtMostHalfASecondToAtMostTwoSeconds() {
    long[] maxima = {500, 1000, 2000, 2000, 2000};
    for (int retries = 0; retries < maxima.length; retries++) {
      for (int i = 0; i < 1000; i++) {
        Duration delay = StateMachine.retryDelay(retries);
        assertTrue(delay.toMillis() >= maxima[retries] / 2 && delay.toMillis() <= maxima[retries], retries + ": " + delay);
      }
    }
  }

}
