package com.github.thxmasj.backend.core;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/// The delays of retrying the processing of an event which triggered an event that may be accepted shortly grow from
/// at most 500 ms to at most 2 s, each shortened by up to half
public class RetryDelayTest {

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
