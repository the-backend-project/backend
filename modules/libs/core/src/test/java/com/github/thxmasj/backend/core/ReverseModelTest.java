package com.github.thxmasj.backend.core;

import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.assemble;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/// A reverse model ends in the trigger it reverses the transition by, so it is refused when it is built if it ends in
/// map(...), whose data nothing would read, rather than failing when the events are rolled back
public class ReverseModelTest {

  enum States implements State {Open}

  static EventType<Void, Void> Opened = EventType.of("Opened", UUID.fromString("4a8c2e6f-1b3d-4f57-9a1c-3e5f7b9d1c42"));
  static EventType<Void, Void> Reversed = EventType.of("Reversed", UUID.fromString("8e2a4c6b-5d7f-4193-b5e7-7a9c1e3f5d86"));
  static EntityType Other = EntityType.of("Other", UUID.fromString("c6e8a0b2-9f1d-4bd5-8f3b-b1d3f5a7e9c0"), Map::of);

  @Test
  public void aReverseModelEndingInMapIsRefused() {
    var builder = onEvent(Opened).to(States.Open).assembleInput();
    var e = assertThrows(IllegalArgumentException.class, () -> builder.reversible(
        assemble((_, _) -> UUID.randomUUID())
            .trigger(Reversed).on(Other).identifiedBy(id -> entityId(id))
            .map(d -> d.t1())
    ));
    assertTrue(e.getMessage().startsWith("The reverse model ends in map(...)"), e.getMessage());
  }

  @Test
  public void aReverseModelMappingBeforeItsTriggerIsAccepted() {
    var builder = onEvent(Opened).to(States.Open).assembleInput();
    assertDoesNotThrow(() -> builder.reversible(
        assemble((_, _) -> UUID.randomUUID())
            .map(id -> id)
            .trigger(Reversed).on(Other).identifiedBy(id -> entityId(id))
    ));
  }

}
