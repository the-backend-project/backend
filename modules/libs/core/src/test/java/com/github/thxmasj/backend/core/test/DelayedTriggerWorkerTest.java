package com.github.thxmasj.backend.core.test;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EventTrigger.trigger;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.internal.database.EventsByEntityId;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/// The worker firing the delayed triggers that are due runs only in the instances which haven't disabled it
@Tag("database")
public class DelayedTriggerWorkerTest {

  enum TimerStates implements State {Running, Expired}

  static EventType<Void, Void> TimerStarted = EventType.of(
      "Timer started",
      UUID.fromString("3f6b2d9e-7a41-4c58-b0e3-9d2a6c8f1e01")
  );
  static EventType<Void, Void> TimerExpired = EventType.of(
      "Timer expired",
      UUID.fromString("3f6b2d9e-7a41-4c58-b0e3-9d2a6c8f1e02")
  );
  static EntityType Timer = EntityType.of(
      "Timer",
      UUID.fromString("3f6b2d9e-7a41-4c58-b0e3-9d2a6c8f1e03"),
      DelayedTriggerWorkerTest::timerTransitions
  );

  private static Map<State, List<TransitionModel<?, ?>>> timerTransitions() {
    return Map.<State, List<TransitionModel<?, ?>>>of(
        Begin, List.of(
            onEvent(TimerStarted).to(TimerStates.Running).assembleInput()
                .trigger(TimerExpired).after(_ -> Duration.ZERO)
                .output()
        ),
        TimerStates.Running, List.of(onEvent(TimerExpired).to(TimerStates.Expired).output()),
        TimerStates.Expired, List.of()
    );
  }

  @Test
  public void delayedTriggerIsFiredByAnInstanceRunningTheWorkerOnly() throws Exception {
    String schema = UUID.randomUUID().toString();
    EventsByEntityId eventsByEntityId = Init.storage(schema, List.of(Timer)).eventsByEntityId();
    UUID timerId;
    try (StateMachine requestsOnly = Init.stateMachineBuilder(schema, List.of(Timer))
        .disableDelayedWorker()
        .disableConditionalWorker()
        .build()) {
      var started = requestsOnly.onEvent(trigger(TimerStarted, Timer)).blockFirst();
      assertNotNull(started);
      timerId = started.entityId();
      // The trigger is due at once, and a worker would poll for it every second
      Thread.sleep(3000);
      assertEquals(1, eventCount(eventsByEntityId, timerId));
    }
    try (StateMachine _ = StateMachine.builder(List.of(Timer), Init.database(), Init.newClient(), schema)
        .disableConditionalWorker()
        .build()) {
      long deadline = System.currentTimeMillis() + Duration.ofSeconds(10).toMillis();
      while (System.currentTimeMillis() < deadline && eventCount(eventsByEntityId, timerId) < 2) Thread.sleep(200);
      assertEquals(2, eventCount(eventsByEntityId, timerId));
    }
  }

  private static int eventCount(EventsByEntityId eventsByEntityId, UUID timerId) {
    return eventsByEntityId.execute(Timer, List.of(TimerStarted, TimerExpired), timerId).block().events().size();
  }

}
