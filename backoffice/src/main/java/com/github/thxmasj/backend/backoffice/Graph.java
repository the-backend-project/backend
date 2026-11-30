package com.github.thxmasj.backend.backoffice;


import com.github.thxmasj.backend.core.BuiltinEventTypes;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.IdEntityType;
import com.github.thxmasj.backend.core.IndexEntityType;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.core.internal.EventTypes;
import com.github.thxmasj.backend.core.internal.ResolvedEntityTypes;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/// Reads the entities of a state machine for the backoffice: their event logs, ids, index keys and pending triggers,
/// and the entities related to them. Like the test API, it knows the entity types as given to the state machine,
/// and the event types through their transitions, and only reads.
///
/// An entity refers to other entities by their entity ids in the data of its events, e.g. an inbox request to the
/// entity its request was processed on. It is referred to by the entities having an index event with its entity id as
/// key, e.g. the inbox and outbox requests of the entity.
final class Graph {

  /// The most entities whose entity ids are looked up at once
  private static final int maxLookup = 200;
  /// The most logs of referrers read along with the log of an entity, for its sequence diagram
  static final int maxRelated = 20;
  /// The timestamps are stored without a zone, and the events of a transaction have the same, which is all a replay
  /// needs to know of them
  private static final Clock utc = Clock.systemUTC();

  private final DatabaseClient client;
  private final String schema;
  private final Map<UUID, EntityType> entityTypes;
  /// The entity types as given to the state machine
  private final List<EntityType> given;
  private final ResolvedEntityTypes resolved;
  /// The event types of the id and index entity types by their ids, for the id and index events of an entity, whose
  /// entity types aren't stored with them
  private final Function<UUID, EventType<?, ?>> idAndIndexEventTypes;
  /// The index event types whose keys are entity ids, by which entities refer to other entities
  private final List<EventType<?, ?>> referenceTypes;
  /// The id event types whose ids are strings or UUIDs, which entities can be searched for by
  private final List<EventType<?, ?>> searchableIdTypes;
  /// The index event types whose keys are strings, which entities can be searched for by
  private final List<EventType<?, ?>> searchableIndexTypes;

  Graph(DatabaseClient client, String schema, List<? extends EntityType> entityTypes) {
    ResolvedEntityTypes resolved = ResolvedEntityTypes.of(entityTypes);
    this.client = client;
    this.schema = schema;
    this.entityTypes = resolved.entityTypesById();
    this.given = List.copyOf(entityTypes);
    this.resolved = resolved;
    this.idAndIndexEventTypes = EventTypes.byId(resolved.eventTypesByEntityType().entrySet().stream()
        .filter(e -> e.getKey() instanceof IdEntityType || e.getKey() instanceof IndexEntityType)
        .flatMap(e -> e.getValue().stream())
        .toList())::get;
    var eventTypesByType = resolved.eventTypesByEntityType();
    var referenceTypes = new LinkedHashSet<EventType<?, ?>>();
    var idTypes = new LinkedHashSet<EventType<?, ?>>();
    var indexTypes = new LinkedHashSet<EventType<?, ?>>();
    eventTypesByType.entrySet().stream()
        .sorted(Comparator.comparing(e -> e.getKey().name()))
        .forEach(e -> {
          for (EventType<?, ?> type : e.getValue()) {
            if (BuiltinEventTypes.ALL.contains(type))
              continue;
            DataType<?> dataType = type.outputDataType();
            if (e.getKey() instanceof IndexEntityType) {
              if (dataType instanceof DataType.UUIDDataType)
                referenceTypes.add(type);
              else if (dataType instanceof DataType.StringDataType)
                indexTypes.add(type);
            } else if (e.getKey() instanceof IdEntityType
                && (dataType instanceof DataType.UUIDDataType || dataType instanceof DataType.StringDataType)) {
              idTypes.add(type);
            }
          }
        });
    this.referenceTypes = List.copyOf(referenceTypes);
    this.searchableIdTypes = List.copyOf(idTypes);
    this.searchableIndexTypes = List.copyOf(indexTypes);
  }

  /// An entity, of an entity type the backoffice may not know if the entity was created by another version of the
  /// application
  ///
  /// @param entityType the entity type, or null if it is unknown
  record Entity(UUID id, UUID entityTypeId, EntityType entityType) {

    String entityTypeName() {
      return entityType != null ? entityType.name() : entityTypeId.toString();
    }

  }

  /// An event of an entity, or an id or index event
  ///
  /// @param type the event type, or null if it is unknown
  record StoredEvent(int number, UUID typeId, EventType<?, ?> type, byte[] data, LocalDateTime timestamp) {

    String typeName() {
      return type != null ? type.name() : typeId.toString();
    }

  }

  /// The event an entity is waiting for, triggered at the deadline if the entity has no other event before that
  record Delayed(int eventNumber, StoredEvent event, LocalDateTime deadline, int attempt) {}

  /// An event an entity is waiting for, triggered when the entities indexed by the key with the reference type all have
  /// a last event of one of the last types
  ///
  /// @param trigger the entity whose event created the trigger
  record Conditional(StoredEvent event, List<String> lastTypes, String referenceType, byte[] indexKey, UUID trigger, int triggerEventNumber) {}

  /// An entity referring to another by an index event with its entity id as key
  record Referrer(Entity entity, String indexType) {}

  /// An entity with everything recorded about it
  record View(
      Entity entity,
      List<StoredEvent> events,
      List<StoredEvent> ids,
      List<StoredEvent> indexKeys,
      Optional<Delayed> delayed,
      List<Conditional> conditionals,
      List<Referrer> referrers
  ) {}

  /// The event logs of an entity and of the entities referring to it, e.g. its inbox and outbox requests, for its
  /// sequence diagram
  ///
  /// @param omitted the number of referrers whose logs are left out, beyond the first [#maxRelated]
  /// @param unknown what the backoffice doesn't know of the logs, e.g. event types of another version of the
  ///                application, for which the logs can't be replayed. Empty if they can.
  record Logs(EventLog log, List<EventLog> related, int omitted, List<String> unknown) {}

  /// An entity found by a search
  ///
  /// @param matchedBy what it was found by, e.g. the name of an id event type
  record Match(Entity entity, String matchedBy) {}

  /// An entity listed with when it was created
  record Listed(Entity entity, LocalDateTime created, String firstEvent) {}

  /// The entity types of entities, which have their own event logs, in the order of their names
  List<EntityType> entityTypes() {
    return entityTypes.values().stream()
        .filter(m -> !(m instanceof IdEntityType) && !(m instanceof IndexEntityType))
        .sorted(Comparator.comparing(EntityType::name))
        .toList();
  }

  Optional<EntityType> entityType(UUID id) {
    return Optional.ofNullable(entityTypes.get(id));
  }

  /// The entity with the entity id. Completes empty if there is none, also for an id or index entity, which has no
  /// entity type stored.
  Mono<Entity> entity(UUID entityId) {
    return entities(List.of(entityId)).flatMap(entities -> Mono.justOrEmpty(entities.get(entityId)));
  }

  /// The entities with the entity ids, by their entity ids. Ids of no entity are left out, as are ids beyond the first
  /// [#maxLookup].
  Mono<Map<UUID, Entity>> entities(Collection<UUID> entityIds) {
    List<UUID> ids = entityIds.stream().distinct().limit(maxLookup).toList();
    if (ids.isEmpty())
      return Mono.just(Map.of());
    var placeholders = new ArrayList<String>();
    for (int i = 0; i < ids.size(); i++)
      placeholders.add(":id" + i);
    var query = client.sql(
            "SELECT EntityId, EntityTypeId FROM \"{schema}\".\"Entity\" WHERE EntityId IN ({ids})"
                .replace("{schema}", schema)
                .replace("{ids}", String.join(",", placeholders))
        )
        .name("Backoffice.Entities");
    for (int i = 0; i < ids.size(); i++)
      query = query.bind("id" + i, ids.get(i));
    return query.map(row -> entity(row.get("EntityId", UUID.class), row.get("EntityTypeId", UUID.class)))
        .all()
        .collect(LinkedHashMap::new, (map, entity) -> map.put(entity.id(), entity));
  }

  /// Everything recorded about the entity. Completes empty if there is no such entity.
  Mono<View> view(UUID entityId) {
    return entity(entityId).flatMap(entity -> Mono.zip(
        events("Event", entityId, eventTypesOf(entity)).collectList(),
        events("IdEvent", entityId, idAndIndexEventTypes).collectList(),
        events("IndexEvent", entityId, idAndIndexEventTypes).collectList(),
        delayed(entityId, eventTypesOf(entity)).map(Optional::of).defaultIfEmpty(Optional.empty()),
        conditionals(entityId, eventTypesOf(entity)).collectList(),
        referrers(entityId).collectList()
    ).map(t -> new View(entity, t.getT1(), t.getT2(), t.getT3(), t.getT4(), t.getT5(), t.getT6())));
  }

  /// The event logs of the entity and of the first [#maxRelated] entities referring to it. Completes empty if there is
  /// no such entity.
  Mono<Logs> logs(UUID entityId) {
    return entity(entityId).flatMap(entity -> referrers(entityId)
        .map(Referrer::entity)
        .distinct(Entity::id)
        .collectList()
        .flatMap(referrers -> Flux.concat(
                Stream.concat(Stream.of(entity), referrers.stream().limit(maxRelated)).map(this::log).toList()
            )
            .collectList()
            .map(read -> new Logs(
                read.getFirst().log(),
                read.subList(1, read.size()).stream().map(Read::log).filter(Objects::nonNull).toList(),
                Math.max(0, referrers.size() - maxRelated),
                read.stream().map(Read::unknown).filter(Objects::nonNull).toList()
            ))));
  }

  /// The log of an entity, or what is unknown of it
  private record Read(EventLog log, String unknown) {}

  private Mono<Read> log(Entity entity) {
    if (entity.entityType() == null)
      return Mono.just(new Read(null, "the entity type " + entity.entityTypeName() + " of " + entity.id()));
    return events("Event", entity.id(), eventTypesOf(entity)).collectList().map(events -> {
      List<String> unknownTypes = events.stream().filter(e -> e.type() == null).map(StoredEvent::typeName).distinct().toList();
      if (!unknownTypes.isEmpty())
        return new Read(null, "the event types " + String.join(", ", unknownTypes) + " of " + entity.entityTypeName() + " " + entity.id());
      return new Read(
          new EventLog(entity.entityType(), entity.id(), events.stream().<Event<?>>map(e -> event(entity.id(), e, e.type())).toList()),
          null
      );
    });
  }

  private static <T> Event<T> event(UUID entityId, StoredEvent stored, EventType<?, T> type) {
    return new Event<>(entityId, stored.number(), type, stored.timestamp(), utc, stored.data());
  }

  /// The entity types as given to the state machine, from which a replay deduces the steps of the entities which
  /// aren't stored
  List<EntityType> givenEntityTypes() {
    return given;
  }

  /// The latest entities of an entity type, created before the entity `before` if it is given. Entity ids are time
  /// ordered, so the latest have the greatest entity ids.
  Flux<Listed> latest(EntityType entityType, UUID before, int limit) {
    var query = client.sql(
            """
            SELECT e.EntityId, ev.Timestamp, ev.Type FROM "{schema}"."Entity" e
            JOIN "{schema}"."Event" ev ON ev.EntityId=e.EntityId AND ev.EventNumber=1
            WHERE e.EntityTypeId=:entityType {before}
            ORDER BY e.EntityId DESC
            OFFSET 0 ROWS FETCH NEXT {limit} ROWS ONLY
            """
                .replace("{schema}", schema)
                .replace("{before}", before != null ? "AND e.EntityId<:before" : "")
                .replace("{limit}", Integer.toString(limit))
        )
        .name("Backoffice.Latest")
        .bind("entityType", entityType.id());
    if (before != null)
      query = query.bind("before", before);
    return query.map(row -> new Listed(
            new Entity(row.get("EntityId", UUID.class), entityType.id(), entityType),
            row.get("Timestamp", LocalDateTime.class),
            typeName(id -> resolved.eventType(entityType, id), row.get("Type", UUID.class))
        ))
        .all();
  }

  /// The entities found by a text: the entity with it as entity id, the entities with it as an id and the entities
  /// indexed by it as key
  Flux<Match> search(String text) {
    UUID uuid = uuid(text);
    var matches = new ArrayList<Flux<Tuple>>();
    if (uuid != null)
      matches.add(Flux.just(new Tuple(uuid, "Entity id")));
    for (EventType<?, ?> type : searchableIdTypes) {
      byte[] key = key(type, text, uuid);
      if (key != null)
        matches.add(entityIdsByKey("IdEvent", type, key).map(id -> new Tuple(id, type.name())));
    }
    for (EventType<?, ?> type : searchableIndexTypes)
      matches.add(entityIdsByKey("IndexEvent", type, DataType.string().marshal(text)).map(id -> new Tuple(id, type.name())));
    if (uuid != null) {
      for (EventType<?, ?> type : referenceTypes)
        matches.add(entityIdsByKey("IndexEvent", type, DataType.uuid().marshal(uuid)).map(id -> new Tuple(id, type.name())));
    }
    return Flux.concat(matches)
        .take(maxLookup)
        .collectList()
        .flatMapMany(found -> entities(found.stream().map(Tuple::entityId).toList())
            .flatMapMany(entities -> Flux.fromIterable(found)
                .filter(t -> entities.containsKey(t.entityId()))
                .map(t -> new Match(entities.get(t.entityId()), t.matchedBy()))));
  }

  private record Tuple(UUID entityId, String matchedBy) {}

  /// The key of an id event type for a text, or null if the text can't be one
  private static byte[] key(EventType<?, ?> type, String text, UUID uuid) {
    if (type.outputDataType() instanceof DataType.UUIDDataType)
      return uuid != null ? DataType.uuid().marshal(uuid) : null;
    return DataType.string().marshal(text);
  }

  private Flux<UUID> entityIdsByKey(String table, EventType<?, ?> type, byte[] key) {
    return client.sql(
            """
            SELECT EntityId FROM "{schema}"."{table}" WHERE Type=:type AND Data=:key
            ORDER BY EntityId DESC
            OFFSET 0 ROWS FETCH NEXT {limit} ROWS ONLY
            """
                .replace("{schema}", schema)
                .replace("{table}", table)
                .replace("{limit}", Integer.toString(maxLookup))
        )
        .name("Backoffice.EntityIdsBy" + table)
        .bind("type", type.id())
        .bind("key", key)
        .map(row -> row.get("EntityId", UUID.class))
        .all()
        .distinct();
  }

  /// The entities referring to the entity by an index event with its entity id as key
  private Flux<Referrer> referrers(UUID entityId) {
    byte[] key = DataType.uuid().marshal(entityId);
    return Flux.fromIterable(referenceTypes)
        .concatMap(type -> entityIdsByKey("IndexEvent", type, key).map(id -> new Tuple(id, type.name())))
        .collectList()
        .flatMapMany(found -> entities(found.stream().map(Tuple::entityId).toList())
            .flatMapMany(entities -> Flux.fromIterable(found)
                .filter(t -> entities.containsKey(t.entityId()))
                .map(t -> new Referrer(entities.get(t.entityId()), t.matchedBy()))));
  }

  /// The event types of the entity's type by their ids, or of any entity type if the entity's type isn't known, e.g. as
  /// it was created by another version of the application
  private Function<UUID, EventType<?, ?>> eventTypesOf(Entity entity) {
    return entity.entityType() != null ? id -> resolved.eventType(entity.entityType(), id) : resolved::anyEventType;
  }

  private Flux<StoredEvent> events(String table, UUID entityId, Function<UUID, EventType<?, ?>> eventTypes) {
    return client.sql(
            "SELECT EventNumber, Type, Data, Timestamp FROM \"{schema}\".\"{table}\" WHERE EntityId=:entityId ORDER BY EventNumber"
                .replace("{schema}", schema)
                .replace("{table}", table)
        )
        .name("Backoffice." + table)
        .bind("entityId", entityId)
        .map(row -> storedEvent(
            row.get("EventNumber", Integer.class),
            row.get("Type", UUID.class),
            row.get("Data", byte[].class),
            row.get("Timestamp", LocalDateTime.class),
            eventTypes
        ))
        .all();
  }

  /// The event the entity is waiting for, unless the entity has had another event since it was scheduled
  private Mono<Delayed> delayed(UUID entityId, Function<UUID, EventType<?, ?>> eventTypes) {
    return client.sql(
            """
            SELECT EventNumber, Type, Data, Deadline, Attempt FROM "{schema}"."DelayedTrigger"
            WHERE EntityId=:entityId
            AND EventNumber=(SELECT COALESCE(MAX(EventNumber), 0) + 1 FROM "{schema}"."Event" WHERE EntityId=:entityId)
            """.replace("{schema}", schema)
        )
        .name("Backoffice.DelayedTrigger")
        .bind("entityId", entityId)
        .map(row -> {
          int eventNumber = row.get("EventNumber", Integer.class);
          return new Delayed(
              eventNumber,
              storedEvent(eventNumber, row.get("Type", UUID.class), row.get("Data", byte[].class), null, eventTypes),
              row.get("Deadline", LocalDateTime.class),
              row.get("Attempt", Integer.class)
          );
        })
        .one();
  }

  private Flux<Conditional> conditionals(UUID entityId, Function<UUID, EventType<?, ?>> eventTypes) {
    return client.sql(
            """
            SELECT Type, Data, Timestamp, LastTypes, ReferenceType, IndexKey, TriggerEntityId, TriggerEventNumber
            FROM "{schema}"."ConditionalTrigger"
            WHERE EntityId=:entityId
            ORDER BY Timestamp, Id
            """.replace("{schema}", schema)
        )
        .name("Backoffice.ConditionalTriggers")
        .bind("entityId", entityId)
        .map(row -> new Conditional(
            storedEvent(0, row.get("Type", UUID.class), row.get("Data", byte[].class), row.get("Timestamp", LocalDateTime.class), eventTypes),
            // The last types and the reference type are of the entity the trigger refers to, whose type isn't stored
            List.of(row.get("LastTypes", String.class).split(",")).stream().map(id -> typeName(uuid(id))).toList(),
            typeName(row.get("ReferenceType", UUID.class)),
            row.get("IndexKey", byte[].class),
            row.get("TriggerEntityId", UUID.class),
            row.get("TriggerEventNumber", Integer.class)
        ))
        .all();
  }

  private StoredEvent storedEvent(int number, UUID typeId, byte[] data, LocalDateTime timestamp, Function<UUID, EventType<?, ?>> eventTypes) {
    return new StoredEvent(number, typeId, eventTypes.apply(typeId), data, timestamp);
  }

  private Entity entity(UUID entityId, UUID entityTypeId) {
    return new Entity(entityId, entityTypeId, entityTypes.get(entityTypeId));
  }

  /// The name of the event type with the id of any entity type, for one whose entity type isn't known
  private String typeName(UUID typeId) {
    return typeName(resolved::anyEventType, typeId);
  }

  /// The name of the event type with the id, or the id if there is none
  private static String typeName(Function<UUID, EventType<?, ?>> eventTypes, UUID typeId) {
    if (typeId == null)
      return "";
    EventType<?, ?> type = eventTypes.apply(typeId);
    return type != null ? type.name() : typeId.toString();
  }

  /// The UUID a text is, or null
  static UUID uuid(String text) {
    if (text == null || text.length() != 36)
      return null;
    try {
      return UUID.fromString(text);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

}
