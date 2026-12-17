package com.github.thxmasj.backend.core.test;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EventTrigger.trigger;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.InputEvent;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/// The events of an action's outcome are emitted to the caller whose event triggered the action, if it still listens.
/// One which stopped listening, e.g. after its first event, doesn't keep the outcome from being processed in full.
@Tag("database")
public class CallerGoneTest {

  enum States implements State { Switching, Lit }

  static EventType<Void, Void> Switched = EventType.of("Switched", UUID.fromString("3e5a7c9e-1b3d-4f5a-8c7e-9f1b3d5f7a61"));
  /// Its data is the id of the lamp
  static EventType<UUID, UUID> Lit = EventType.of("Lit", UUID.fromString("4f6b8d0f-2c4e-4a6b-9d8f-0a2c4e6a8b72"), DataType.uuid());
  /// The outcome of the action of the outcome's transition
  static EventType<Void, Void> Reported = EventType.of("Reported", UUID.fromString("6b8d0f2b-4e6a-4c8d-9f0b-2c4e6a8c0d94"));

  /// The lamps whose outcome's action was run
  static final Map<UUID, CompletableFuture<Void>> reported = new ConcurrentHashMap<>();

  /// Gives its outcome once the caller has had its first event and stopped listening
  static Action<UUID> switching = new Action<>() {
    @Override public String name() {return "Switching";}
    @Override public List<EventType<?, ?>> outcomes() {return List.of(Lit);}
    @Override public Duration timeout() {return Duration.ofSeconds(10);}
    @Override public Mono<InputEvent<?>> execute(UUID lampId, Duration timeLeft) {
      return Mono.delay(Duration.ofMillis(300)).thenReturn(new InputEvent<>(Lit, lampId));
    }
    @Override public InputEvent<?> failed(Throwable failure) {throw new IllegalStateException("Not switched", failure);}
  };

  /// The action of the outcome's transition
  static Action<UUID> reporting = new Action<>() {
    @Override public String name() {return "Reporting";}
    @Override public List<EventType<?, ?>> outcomes() {return List.of(Reported);}
    @Override public Duration timeout() {return Duration.ofSeconds(10);}
    @Override public Mono<InputEvent<?>> execute(UUID lampId, Duration timeLeft) {
      reported.computeIfAbsent(lampId, _ -> new CompletableFuture<>()).complete(null);
      return Mono.just(new InputEvent<>(Reported, null));
    }
    @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(Reported, null);}
  };

  static EntityType Lamp = EntityType.of("Lamp", UUID.fromString("5a7c9e1a-3d5f-4b7c-8e9a-1b3d5f7b9c83"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(Switched).to(States.Switching)
              .assemble(c -> c.log().entityId())
              .trigger(switching).with(lampId -> lampId)
              .output()
      ),
      States.Switching, List.of(
          onEvent(Lit).to(States.Lit)
              .assembleInput()
              .trigger(reporting).with(lampId -> lampId)
              .output(d -> d)
      ),
      States.Lit, List.of(onEvent(Reported).toSelf().output())
  ));

  @Test
  public void outcomeStoredAfterItsCallerStoppedListeningRunsTheActionsOfItsTransition() throws Exception {
    StateMachine machine = Init.stateMachine(UUID.randomUUID().toString(), List.of(Lamp));

    UUID lampId = machine.onEvent(trigger(Switched, Lamp)).blockFirst(Duration.ofSeconds(20)).entityId();

    // Fails with a TimeoutException if the action isn't run
    reported.computeIfAbsent(lampId, _ -> new CompletableFuture<>()).get(10, TimeUnit.SECONDS);
  }

}
