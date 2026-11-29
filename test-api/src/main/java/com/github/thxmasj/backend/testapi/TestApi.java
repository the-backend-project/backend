package com.github.thxmasj.backend.testapi;


import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.GroupedDataType;
import com.github.thxmasj.backend.core.IdEntityType;
import com.github.thxmasj.backend.core.IndexEntityType;
import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.core.database.UnknownEntity;
import com.github.thxmasj.backend.core.internal.DelayedEvent;
import com.github.thxmasj.backend.core.internal.database.ChangeState;
import com.github.thxmasj.backend.core.internal.ResolvedEntityTypes;
import com.github.thxmasj.backend.core.internal.database.ChangeState.Change;
import com.github.thxmasj.backend.core.internal.database.EntitiesByIndex;
import com.github.thxmasj.backend.core.internal.database.EventsByEntityId;
import com.github.thxmasj.backend.core.internal.database.EventsByIdEvent;
import com.github.thxmasj.backend.core.internal.database.EventsByLastIndexEvent;
import com.github.thxmasj.backend.core.internal.database.Mappers;
import com.github.thxmasj.backend.core.internal.database.Storage;
import com.github.thxmasj.backend.core.internal.database.StorageProvider;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import javax.sql.DataSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/// The API tests use to look into and manipulate the database of a state machine, instead of querying its tables
/// directly. It knows the entity types only as given to the state machine, so it works with any
/// of them, and the tests using it do not depend on how the data is stored.
///
/// Some of its operations bypass the transitions, e.g. by appending events that no transition has accepted, and are
/// meant for putting entities in a specific state before a test. It is therefore not to be used in production code.
public class TestApi {

  private final DatabaseClient client;
  private final String schema;
  private final Clock clock;
  private final ResolvedEntityTypes resolved;
  private final Function<UUID, EventType<?, ?>> eventTypeMapper;
  private final EventsByEntityId eventsByEntityId;
  private final EventsByIdEvent eventsByIdEvent;
  private final EventsByLastIndexEvent eventsByLastIndexEvent;
  private final EntitiesByIndex entitiesByIndex;
  private final ChangeState changeState;
  /// Whether a delayed trigger is still pending, i.e. its event number follows the entity's last event
  private final String pending;

  /// The database is the one behind the data source (see [Database#of(DataSource)])
  ///
  /// @param entityTypes the entity types given to the state machine, which with those their transitions trigger
  ///                     events on give the entity types and event types
  public TestApi(
      DataSource dataSource,
      String schemaName,
      List<? extends EntityType> entityTypes,
      Clock clock
  ) {
    Database database = Database.of(dataSource);
    this(database, database.client(dataSource), schemaName, entityTypes, clock);
  }

  /// @param client a client of the database
  /// @param entityTypes the entity types given to the state machine, which with those their transitions trigger
  ///                     events on give the entity types and event types
  public TestApi(
      Database database,
      DatabaseClient client,
      String schemaName,
      List<? extends EntityType> entityTypes,
      Clock clock
  ) {
    this.client = client;
    this.schema = schemaName;
    this.clock = clock;
    ResolvedEntityTypes resolved = ResolvedEntityTypes.of(entityTypes);
    this.resolved = resolved;
    this.eventTypeMapper = Mappers.eventTypeMapper(resolved.eventTypes());
    Storage storage = StorageProvider.storage(database, client, resolved, schemaName, clock);
    this.eventsByEntityId = storage.eventsByEntityId();
    this.eventsByIdEvent = storage.eventsByIdEvent();
    this.eventsByLastIndexEvent = storage.eventsByLastIndexEvent();
    this.entitiesByIndex = storage.entitiesByIndex();
    this.changeState = storage.changeState();
    // The queries of the test API quote identifiers and use OFFSET/FETCH, so that they work in both SQL Server and
    // PostgreSQL
    this.pending = "EventNumber=(SELECT COALESCE(MAX(EventNumber), 0) + 1 FROM \"{schema}\".\"Event\" WHERE EntityId=:entityId)";
  }

  /// The event log of an entity, whose entity type is the one it was created with. Completes empty if there is no such
  /// entity. Id and index entities are not found this way, as they have no entity type of their own stored; use
  /// [#eventLog(EntityType, UUID)] for those.
  public Mono<EventLog> eventLog(UUID entityId) {
    return client.sql("SELECT EntityTypeId FROM \"{schema}\".\"Entity\" WHERE EntityId=:entityId".replace("{schema}", schema))
        .name("TestApi.EntityType")
        .bind("entityId", entityId)
        .map(row -> row.get("EntityTypeId", UUID.class))
        .one()
        .flatMap(entityTypeId -> eventLog(entityType(entityTypeId), entityId));
  }

  /// The event log of an entity of an entity type, including id and index entities. Completes empty if the entity has
  /// no events.
  public Mono<EventLog> eventLog(EntityType entityType, UUID entityId) {
    if (!resolved.runs(entityType))
      return Mono.error(resolved.notRun(entityType, "the test API"));
    return eventsByEntityId.execute(entityType, eventTypes(entityType), entityId)
        .onErrorResume(UnknownEntity.class, _ -> Mono.empty());
  }

  /// The event log of the entity having an id, e.g. a merchant id. Completes empty if no entity has the id.
  public <T> Mono<EventLog> eventLogById(EventType<?, T> idType, T id) {
    return eventsByIdEvent.execute(idType, idType.outputDataType().marshal(id));
  }

  /// The last id of a type of an entity. Completes empty if the entity has no such id.
  public <T> Mono<T> id(UUID entityId, EventType<?, T> idType) {
    return client.sql(
            """
            SELECT Data FROM "{schema}"."IdEvent"
            WHERE EntityId=:entityId AND Type=:type
            ORDER BY EventNumber DESC
            OFFSET 0 ROWS FETCH NEXT 1 ROWS ONLY
            """.replace("{schema}", schema)
        )
        .name("TestApi.Id")
        .bind("entityId", entityId)
        .bind("type", idType.id())
        .map(row -> idType.outputDataType().unmarshal(row.get("Data", byte[].class)))
        .one();
  }

  /// The event logs of the entities indexed by a key, in the order of their entity ids
  public <T> Flux<EventLog> entitiesByIndex(EventType<?, T> indexType, T key) {
    return entitiesByIndex.execute(indexType.outputDataType().marshal(key), indexType);
  }

  /// The event log of the last entity of a group, e.g. the current settlement of a merchant, i.e. the entity whose
  /// index event of the type has the greatest data of the group. Completes empty if the group has no entities.
  ///
  /// @param entityType the entity type of the indexed entities
  /// @param indexType an event type whose output data type is a [GroupedDataType] with groups of type `G`
  @SuppressWarnings("unchecked")
  public <G> Mono<EventLog> lastIndexed(EntityType entityType, EventType<?, ?> indexType, G group) {
    if (!resolved.runs(entityType))
      return Mono.error(resolved.notRun(entityType, "the test API"));
    if (!(indexType.outputDataType() instanceof GroupedDataType<?, ?> dataType))
      return Mono.error(new IllegalArgumentException("Data type of index event type " + indexType.name() + " is not grouped"));
    byte[] marshalledGroup = ((GroupedDataType<?, G>) dataType).marshalGroup(group);
    return eventsByLastIndexEvent.execute(entityType, eventTypes(entityType), indexType.id(), marshalledGroup, 1);
  }

  /// An event an entity is waiting for, triggered when the deadline has passed if the entity has no other event before
  /// that
  ///
  /// @param eventNumber the number the event will get
  /// @param attempt the number of times the event has been attempted, which is incremented as an attempt is started
  public record ScheduledEvent(
      UUID entityId,
      EntityType entityType,
      int eventNumber,
      EventType<?, ?> type,
      LocalDateTime deadline,
      int attempt
  ) {}

  /// The event the entity is waiting for. Completes empty if there is none, also if the entity has had another event
  /// since the event was scheduled, as it will then never be triggered.
  public Mono<ScheduledEvent> delayedTrigger(UUID entityId) {
    return client.sql(
            """
            SELECT EntityTypeId, EventNumber, Type, Deadline, Attempt
            FROM "{schema}"."DelayedTrigger"
            WHERE EntityId=:entityId AND {pending}
            """.replace("{pending}", pending).replace("{schema}", schema)
        )
        .name("TestApi.DelayedTrigger")
        .bind("entityId", entityId)
        .map(row -> new ScheduledEvent(
            entityId,
            entityType(row.get("EntityTypeId", UUID.class)),
            row.get("EventNumber", Integer.class),
            eventType(entityType(row.get("EntityTypeId", UUID.class)), row.get("Type", UUID.class)),
            row.get("Deadline", LocalDateTime.class),
            row.get("Attempt", Integer.class)
        ))
        .one();
  }

  /// An event an entity is waiting for, triggered when the entities indexed by the key with the reference type all have
  /// a last event of one of the last types
  ///
  /// @param triggerEntityId the entity whose event created the trigger
  /// @param triggerEventNumber the number of the event that created the trigger
  public record PendingConditionalTrigger(
      UUID id,
      UUID entityId,
      EntityType entityType,
      EventType<?, ?> type,
      List<EventType<?, ?>> lastTypes,
      EventType<?, ?> referenceType,
      byte[] indexKey,
      UUID triggerEntityId,
      int triggerEventNumber
  ) {}

  /// The events the entity is waiting for on conditions, in the order they were created
  public Flux<PendingConditionalTrigger> conditionalTriggers(UUID entityId) {
    return client.sql(
            """
            SELECT Id, EntityTypeId, Type, LastTypes, ReferenceType, IndexKey, TriggerEntityId, TriggerEventNumber
            FROM "{schema}"."ConditionalTrigger"
            WHERE EntityId=:entityId
            ORDER BY Timestamp, Id
            """.replace("{schema}", schema)
        )
        .name("TestApi.ConditionalTriggers")
        .bind("entityId", entityId)
        .map(row -> new PendingConditionalTrigger(
            row.get("Id", UUID.class),
            entityId,
            entityType(row.get("EntityTypeId", UUID.class)),
            eventType(entityType(row.get("EntityTypeId", UUID.class)), row.get("Type", UUID.class)),
            // The last types and the reference type are of the entity the trigger refers to, whose type isn't stored
            Arrays.stream(row.get("LastTypes", String.class).split(","))
                .map(UUID::fromString)
                .<EventType<?, ?>>map(this::eventType)
                .toList(),
            eventType(row.get("ReferenceType", UUID.class)),
            row.get("IndexKey", byte[].class),
            row.get("TriggerEntityId", UUID.class),
            row.get("TriggerEventNumber", Integer.class)
        ))
        .all();
  }

  /// Appends an event to the event log of an entity without any transition, creating the entity if it has no events.
  /// The event is stored as if a transition had accepted it, so the event the entity was waiting for is no longer
  /// triggered, but it triggers no other events and is not validated against the entity's state. For id and index entities the event
  /// is an id or index event, so an id must not be taken by another entity.
  public <T> Mono<Event<T>> append(EntityType entityType, UUID entityId, EventType<?, T> type, T data) {
    if (!resolved.runs(entityType))
      return Mono.error(resolved.notRun(entityType, "the test API"));
    String table = switch (entityType) {
      case IdEntityType _ -> "IdEvent";
      case IndexEntityType _ -> "IndexEvent";
      default -> "Event";
    };
    return client.sql(
            "SELECT COALESCE(MAX(EventNumber), 0) + 1 AS EventNumber FROM \"{schema}\".\"{table}\" WHERE EntityId=:entityId"
                .replace("{schema}", schema)
                .replace("{table}", table)
        )
        .name("TestApi.NextEventNumber")
        .bind("entityId", entityId)
        .map(row -> row.get("EventNumber", Integer.class))
        .one()
        .map(eventNumber -> new Event<>(entityId, eventNumber, type, clock, data))
        .flatMap(event -> changeState.execute(ZonedDateTime.now(clock), UUID.randomUUID().toString(), List.of(change(entityType, entityId, event)))
            .then(Mono.just(event)));
  }

  /// Makes the event the entity is waiting for due now, so that it is triggered without waiting for its deadline.
  /// Completes with whether the entity was waiting for an event.
  public Mono<Boolean> expireDelayedTrigger(UUID entityId) {
    return client.sql(
            "UPDATE \"{schema}\".\"DelayedTrigger\" SET Deadline=:now WHERE EntityId=:entityId AND {pending}"
                .replace("{pending}", pending)
                .replace("{schema}", schema)
        )
        .name("TestApi.ExpireDelayedTrigger")
        .bind("now", LocalDateTime.now(clock))
        .bind("entityId", entityId)
        .update()
        .map(count -> count > 0);
  }

  /// Cancels the events all entities are waiting for, e.g. to start a test with no pending work from earlier tests.
  /// Completes with the number of events cancelled.
  public Mono<Integer> deleteDelayedTriggers() {
    return client.sql("DELETE FROM \"{schema}\".\"DelayedTrigger\"".replace("{schema}", schema))
        .name("TestApi.DeleteDelayedTriggers")
        .update();
  }

  /// The entity type with the id, e.g. of an event log read
  private EntityType entityType(UUID id) {
    EntityType entityType = resolved.entityTypesById().get(id);
    if (entityType == null)
      throw new IllegalStateException("Unknown entity type " + id + ". Is it in the entity types given to the test API?");
    return entityType;
  }

  private List<EventType<?, ?>> eventTypes(EntityType entityType) {
    return resolved.eventTypesByEntityType().get(entityType);
  }

  /// The event type with the id of any entity type, for an event type whose entity type isn't known. The ids of event
  /// types are unique within an entity type only, e.g. every outbox request has event types with the same ids, so it is
  /// one of them.
  private EventType<?, ?> eventType(UUID id) {
    EventType<?, ?> eventType = eventTypeMapper.apply(id);
    if (eventType == null)
      throw new IllegalStateException("Unknown event type " + id + ". Is it in the entity types given to the test API?");
    return eventType;
  }

  /// The event type of the entity type with the id
  private EventType<?, ?> eventType(EntityType entityType, UUID id) {
    EventType<?, ?> eventType = resolved.eventType(entityType, id);
    if (eventType == null)
      throw new IllegalStateException("Unknown event type " + id + " of " + entityType.name() + ". Is it in the entity types given to the test API?");
    return eventType;
  }

  private static Change change(EntityType entityType, UUID entityId, Event<?> event) {
    return new Change() {
      @Override public EntityType entityType() {return entityType;}
      @Override public UUID entityId() {return entityId;}
      @Override public Event<?> newEvent() {return event;}
      @Override public DelayedEvent<?> delayedEvent() {return null;}
    };
  }

}
