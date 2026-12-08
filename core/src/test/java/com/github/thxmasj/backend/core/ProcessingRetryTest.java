package com.github.thxmasj.backend.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.StateMachine.RejectedEvent;
import com.github.thxmasj.backend.core.internal.database.EventAlreadyExists;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
    assertEquals(3, attempts(Context.of(StateMachine.RETRY_DEADLINE, System.nanoTime() + Duration.ofMillis(100).toNanos())));
  }

  /// A processing done again as another transaction stored an event first, for a caller with a timeout which is
  /// about to give up, is done again at once, not after a random delay of up to a second, so that it ends before the
  /// caller gives up (#430). It is still done again at most three times.
  @Test
  public void processingOfACallerAboutToGiveUpIsDoneAgainAfterAConflictAtOnce() {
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
                StateMachine.CALLER_DEADLINE, start + Duration.ofMillis(500).toNanos(),
                StateMachine.RETRY_DEADLINE, start - 1
            ))
            .block(Duration.ofSeconds(20))
    );

    assertSame(conflict, failure);
    assertEquals(4, attempts.get());
    assertTrue(System.nanoTime() - start < Duration.ofMillis(200).toNanos());
  }

  /// The random delay after a conflict, which keeps conflicting processings apart, is kept as long as the caller can
  /// wait for it, whatever the deadline of the retries of a rejection, and when there is no caller with a timeout
  @Test
  public void delayAfterAConflictIsRandomUnlessItGoesPastTheCallersDeadline() {
    long now = System.nanoTime();
    long millis = Duration.ofMillis(1).toNanos();
    // No caller with a timeout
    assertEquals(Duration.ofMillis(700), StateMachine.conflictDelay(700 * millis, null, now));
    // A caller waiting much longer
    assertEquals(Duration.ofMillis(700), StateMachine.conflictDelay(700 * millis, now + 20_000 * millis, now));
    // A caller waiting 1.3 s more: not past a second before its deadline
    assertEquals(Duration.ofMillis(300), StateMachine.conflictDelay(700 * millis, now + 1300 * millis, now));
    // A caller waiting less than a second more
    assertEquals(Duration.ZERO, StateMachine.conflictDelay(700 * millis, now + 500 * millis, now));
    // A caller which has given up
    assertEquals(Duration.ofMillis(700), StateMachine.conflictDelay(700 * millis, now - 1, now));
  }

  /// The outcome of an action is retried for 10 s, or until a second before the deadline of the caller whose event
  /// triggered the action, if that is sooner and the caller is still waiting (#430)
  @Test
  public void outcomeIsRetriedUntilASecondBeforeTheCallersDeadlineWhileTheCallerWaits() {
    long now = System.nanoTime();
    long seconds = Duration.ofSeconds(1).toNanos();
    // No caller with a timeout, e.g. a worker's trigger, or a caller without one
    assertEquals(now + 10 * seconds, StateMachine.outcomeRetryDeadline(now, null));
    // A caller waiting longer than the retries
    assertEquals(now + 10 * seconds, StateMachine.outcomeRetryDeadline(now, now + 20 * seconds));
    // A caller waiting three more seconds
    assertEquals(now + 2 * seconds, StateMachine.outcomeRetryDeadline(now, now + 3 * seconds));
    // A caller waiting less than a second more: the rejection is handled at once
    assertEquals(now - seconds / 2, StateMachine.outcomeRetryDeadline(now, now + seconds / 2));
    // A caller which has given up
    assertEquals(now + 10 * seconds, StateMachine.outcomeRetryDeadline(now, now - 1));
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
