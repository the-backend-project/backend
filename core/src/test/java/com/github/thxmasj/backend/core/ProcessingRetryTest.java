package com.github.thxmasj.backend.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.StateMachine.RejectedEvent;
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

  /// As a worker's processing, which leaves its trigger to be fired again instead
  @Test
  public void processingWithoutDeadlineIsNotDoneAgain() {
    assertEquals(1, attempts(Context.empty()));
  }

  @Test
  public void processingAfterItsDeadlineIsNotDoneAgain() {
    assertEquals(1, attempts(Context.of(StateMachine.RETRY_DEADLINE, System.nanoTime() - 1)));
  }

  /// The first delay is at least 250 ms, but no delay goes past the deadline, so the second attempt comes after it, and
  /// is the last
  @Test
  public void processingIsDoneAgainUntilItsDeadline() {
    assertEquals(2, attempts(Context.of(StateMachine.RETRY_DEADLINE, System.nanoTime() + Duration.ofMillis(100).toNanos())));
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
