package com.github.thxmasj.backend.core.internal;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.database.MappingFailure;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

public class ResolvedEntityTypesTest {

  /// Event types of different entity types may have the same id. Each is found by its own entity type, and any of them
  /// where the entity type isn't known.
  @Test
  public void eventTypesOfDifferentEntityTypesWithTheSameIdAreEachFoundByTheirEntityType() {
    var id = UUID.randomUUID();
    EventType<Void, Void> placed = EventType.of("Placed", id);
    EventType<Void, Void> sent = EventType.notStored("Sent", id);
    var orders = EntityType.of("Orders", UUID.randomUUID(), () -> Map.of(Begin, List.of(onEvent(placed).toSelf().output())));
    var parcels = EntityType.of("Parcels", UUID.randomUUID(), () -> Map.of(Begin, List.of(onEvent(sent).toSelf().output())));
    var resolved = ResolvedEntityTypes.of(List.of(orders, parcels));
    assertThat(resolved.eventType(orders, id)).isSameAs(placed);
    assertThat(resolved.eventType(parcels, id)).isSameAs(sent);
    assertThat(resolved.requireAnyEventType(id)).isIn(placed, sent);
    assertThatThrownBy(() -> resolved.requireEventType(null, id))
        .isInstanceOf(MappingFailure.class)
        .hasMessage("No event type for type id " + id);
    var unknown = UUID.randomUUID();
    assertThatThrownBy(() -> resolved.requireAnyEventType(unknown))
        .isInstanceOf(MappingFailure.class)
        .hasMessage("No event type for type id " + unknown);
  }
}
