package com.github.thxmasj.backend.core.internal.database;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.internal.database.ChangeState.Change;
import java.util.List;
import java.util.UUID;

/// An event with the number of one being stored exists, as another transaction stored it first
public class EventAlreadyExists extends RuntimeException {

  /// The entity and number of the event which exists, or nulls and 0 if the database's report of it couldn't be read.
  /// The entity type tells the entities sharing an entity id apart: an entity, its id entity and its index entity.
  private final EntityType entityType;
  private final UUID entityId;
  private final int eventNumber;

  /// An event exists, but the database's report doesn't tell which
  public EventAlreadyExists(Throwable cause) {
    super("An event being stored already exists", cause);
    this.entityType = null;
    this.entityId = null;
    this.eventNumber = 0;
  }

  /// The event of the change exists
  public EventAlreadyExists(Change change, List<Change> changes, Throwable cause) {
    super(
        "Event " + change.newEvent().eventNumber() + " on entity " + change.entityType().name() + ":" +
            change.entityId() + " already exists. Changes:\n" + changes,
        cause
    );
    this.entityType = change.entityType();
    this.entityId = change.entityId();
    this.eventNumber = change.newEvent().eventNumber();
  }

  /// Whether the event which exists is the one of the number on the entity, or a later one. An entity's events are
  /// numbered without gaps, so a later event existing means that the one of the number does too. When a change stores
  /// several events on the entity, the database may report a conflict on any of them, not necessarily the first.
  public boolean isOfOrAfter(EntityType entityType, UUID entityId, int eventNumber) {
    return isOn(entityType, entityId) && this.eventNumber >= eventNumber;
  }

  /// Whether the event which exists is one of the entity, and not of another one with the same entity id, such as its
  /// id or index entity
  public boolean isOn(EntityType entityType, UUID entityId) {
    return this.entityType != null && entityType.id().equals(this.entityType.id()) && entityId.equals(this.entityId);
  }

}
