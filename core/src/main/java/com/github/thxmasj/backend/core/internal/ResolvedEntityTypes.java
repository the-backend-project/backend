package com.github.thxmasj.backend.core.internal;

import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toMap;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EntityTypeGroup;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.database.MappingFailure;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/// The entity types a state machine runs, with their event types, worked out once from the entity types given, for
/// the state machine, its storage, the test API and the backoffice. The ids of event types are unique within an entity
/// type, not across them: e.g. every outbox request has event types with the same ids, of its own data types. So an
/// event type is looked up by its id with [#eventType(EntityType, UUID)], or with [#anyEventType(UUID)] where its
/// entity type isn't known.
public final class ResolvedEntityTypes {

  private final List<EntityType> entityTypes;
  private final Map<UUID, EntityType> entityTypesById;
  private final Map<EntityType, List<EventType<?, ?>>> eventTypesByEntityType;
  private final List<EventType<?, ?>> eventTypes;
  private final Map<EntityType, Map<UUID, EventType<?, ?>>> eventTypesByIds;
  private final Map<UUID, EventType<?, ?>> anyEventTypes;

  private ResolvedEntityTypes(List<EntityType> resolved) {
    this.entityTypes = List.copyOf(resolved);
    this.entityTypesById = Map.copyOf(resolved.stream().collect(toMap(EntityType::id, identity())));
    this.eventTypesByEntityType = Map.copyOf(EventTypes.eventTypesByEntityType(resolved));
    this.eventTypes = EventTypes.eventTypes(resolved);
    this.eventTypesByIds = Map.copyOf(eventTypesByEntityType.entrySet().stream()
        .collect(toMap(Map.Entry::getKey, e -> EventTypes.byId(e.getValue()))));
    this.anyEventTypes = EventTypes.byId(eventTypes);
  }

  /// The entity types given, and those their transitions trigger events on (see [EntityType#reachable(List)])
  public static ResolvedEntityTypes of(List<? extends EntityType> entityTypes) {
    return ofResolved(EntityTypes.resolve(entityTypes));
  }

  /// The entity types already resolved, e.g. by `EntityTypeChecks`, which checks them too
  public static ResolvedEntityTypes ofResolved(List<EntityType> resolved) {
    return new ResolvedEntityTypes(resolved);
  }

  /// The entity types given, and those their transitions trigger events on
  public List<EntityType> entityTypes() {
    return entityTypes;
  }

  /// The entity types by their ids
  public Map<UUID, EntityType> entityTypesById() {
    return entityTypesById;
  }

  /// The event types of each entity type, including the builtin event types
  public Map<EntityType, List<EventType<?, ?>>> eventTypesByEntityType() {
    return eventTypesByEntityType;
  }

  /// The event types of all the entity types, including the builtin event types. Event types of different entity types
  /// may have the same id.
  public List<EventType<?, ?>> eventTypes() {
    return eventTypes;
  }

  /// The event type of the entity type with the id, or null if it has none. The ids of event types are unique within an
  /// entity type, not across them: e.g. every outbox request has event types with the same ids, of its own data types.
  public EventType<?, ?> eventType(EntityType entityType, UUID id) {
    if (entityType == null)
      return null;
    Map<UUID, EventType<?, ?>> byId = eventTypesByIds.get(entityType);
    return byId != null ? byId.get(id) : null;
  }

  /// The entity type with the id, for something stored of it, e.g. a trigger read from its table
  ///
  /// @throws MappingFailure if the state machine doesn't run an entity type with the id, e.g. as the entity type was
  ///                        removed, or the row is of another state machine on the same schema
  public EntityType requireEntityType(UUID id) {
    EntityType entityType = entityTypesById.get(id);
    if (entityType == null)
      throw new MappingFailure("No entity type for id " + id);
    return entityType;
  }

  /// The event type of the entity type with the id, for something stored of it, e.g. the event of a trigger
  ///
  /// @throws MappingFailure if the entity type has no event type with the id
  public EventType<?, ?> requireEventType(EntityType entityType, UUID id) {
    EventType<?, ?> eventType = eventType(entityType, id);
    if (eventType == null)
      throw new MappingFailure("No event type for type id " + id + (entityType != null ? " in entity type " + entityType.name() : ""));
    return eventType;
  }

  /// The event type with the id of any entity type, or null if none has it, for an event type whose entity type isn't
  /// known, e.g. the reference type of a conditional trigger, which is of the entity it refers to. It is only to be
  /// used for its id and name, as event types of other entity types may have the same id.
  public EventType<?, ?> anyEventType(UUID id) {
    return anyEventTypes.get(id);
  }

  /// The event type with the id of any entity type, see [#anyEventType(UUID)], for something stored, e.g. the reference
  /// type of a conditional trigger
  ///
  /// @throws MappingFailure if no entity type has an event type with the id
  public EventType<?, ?> requireAnyEventType(UUID id) {
    EventType<?, ?> eventType = anyEventType(id);
    if (eventType == null)
      throw new MappingFailure("No event type for type id " + id);
    return eventType;
  }

  /// Whether the entity type is one of those run, the same instance. Another instance with its id isn't, as it may
  /// differ, e.g. be created from other configuration.
  public boolean runs(EntityType entityType) {
    return !(entityType instanceof EntityTypeGroup) && entityTypesById.get(entityType.id()) == entityType;
  }

  /// The failure of using an entity type which isn't run, see [#runs(EntityType)]
  ///
  /// @param runner what runs the entity types, e.g. "the state machine", for the message
  public IllegalArgumentException notRun(EntityType entityType, String runner) {
    EntityType sameId = entityTypesById.get(entityType.id());
    return new IllegalArgumentException(sameId == null
        ? "Entity type " + entityType.name() + " with id " + entityType.id() + " is not run by " + runner
        : "Entity type " + entityType.name() + " is another instance than the one with its id run by " + runner +
            ", e.g. as it is created again from configuration. Use the one run, e.g. from the entityTypes() of the " +
            "state machine");
  }
}
