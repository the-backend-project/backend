package com.github.thxmasj.backend.core.test;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EventTrigger.trigger;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.InputEvent;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/// An event given to the state machine by an action, or by anything else run in the processing of another event, is
/// processed for a caller of its own, whose events are emitted to it. The events stored on the entity of the other
/// event are still emitted to that event's caller.
@Tag("database")
public class NestedOnEventTest {

  enum States implements State { Inviting, Hosting, Greeted }

  static final AtomicReference<StateMachine> machine = new AtomicReference<>();

  static EventType<Void, Void> Invited = EventType.of("Invited", UUID.fromString("7e9a1c3e-5b7d-4f9a-8c1e-3f5b7d9f1a11"));
  static EventType<Void, Void> Welcomed = EventType.of("Welcomed", UUID.fromString("8f0b2d4f-6c8e-4a0b-9d2f-4a6c8e0a2b22"));
  /// Its data is the id of the host
  static EventType<UUID, UUID> GuestArrived = EventType.of("Guest arrived", UUID.fromString("9a1c3e5a-7d9f-4b1c-8e3a-5b7d9f1b3c33"), DataType.uuid());

  /// Gives the guest's arrival to the state machine, with no outcome of its own
  static Action<UUID> inviting = new Action<>() {
    @Override public String name() {return "Inviting";}
    @Override public Duration timeout() {return Duration.ZERO;}
    @Override public Mono<InputEvent<?>> execute(UUID hostId) {
      return machine.get().onEvent(trigger(GuestArrived, Guest), hostId).then(Mono.empty());
    }
  };

  static EntityType Host = EntityType.of("Host", UUID.fromString("0b2d4f6b-8e0a-4c2d-9f4b-6c8e0a2c4d44"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(Invited).to(States.Inviting)
              .assemble(c -> c.log().entityId())
              .trigger(inviting).with(hostId -> hostId)
              .output()
      ),
      States.Inviting, List.of(onEvent(Welcomed).to(States.Hosting).output()),
      States.Hosting, List.of()
  ));

  static EntityType Guest = EntityType.of("Guest", UUID.fromString("1c3e5a7c-9f1b-4d3e-8a5c-7d9f1b3d5e55"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(GuestArrived).to(States.Greeted)
              .assembleInput()
              .trigger(Welcomed).on(Host).identifiedBy(hostId -> entityId(hostId))
              .output(d -> d.t1())
      ),
      States.Greeted, List.of()
  ));

  @Test
  public void eventsStoredOnTheEntityOfTheCallerByAnotherCallAreEmittedToTheCaller() {
    machine.set(Init.stateMachine(UUID.randomUUID().toString(), List.of(Host, Guest)));

    List<Event<?>> events = machine.get().onEvent(trigger(Invited, Host)).take(2).collectList().block(Duration.ofSeconds(20));

    assertEquals(List.of(Invited, Welcomed), events.stream().map(Event::type).toList());
  }

}
