package com.github.thxmasj.backend.core.internal.database;


import com.github.thxmasj.backend.core.Change;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.core.database.Row;
import com.github.thxmasj.backend.core.internal.ResolvedEntityTypes;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import reactor.core.publisher.Flux;

public class ConditionalTriggers {

  private final DatabaseClient databaseClient;
  private final Clock clock;
  private final ResolvedEntityTypes resolved;
  private final String sql;

  /// @param sql the SQL selecting the oldest conditional triggers whose condition is met, at most `:limit` of them
  public ConditionalTriggers(
      DatabaseClient databaseClient,
      String sql,
      ResolvedEntityTypes resolved,
      Clock clock
  ) {
    this.databaseClient = databaseClient;
    this.resolved = resolved;
    this.clock = clock;
    this.sql = sql;
  }

  /**
   * The oldest waiting conditional triggers whose condition is met, at most the given limit.
   */
  public Flux<Change.ConditionalTrigger<?>> execute(int limit) {
    return databaseClient.sql(sql)
        .name("ConditionalTriggers")
        .bind("limit", limit)
        .<Change.ConditionalTrigger<?>>map(this::map)
        .all();
  }

  private Change.ConditionalTrigger<?> map(Row row) {
    UUID entityTypeId = row.get("EntityTypeId", UUID.class);
    EntityType entityType = resolved.requireEntityType(entityTypeId);
    return create(
        row.get("Id", UUID.class),
        new EventReference(row.get("TriggerEntityId", UUID.class), row.get("TriggerEventNumber", Integer.class)),
        entityType,
        row.get("EntityId", UUID.class),
        resolved.requireEventType(entityType, row.get("Type", UUID.class)),
        row.get("Data", byte[].class),
        ZonedDateTime.of(row.get("Timestamp", LocalDateTime.class), clock.getZone()),
        resolved.requireAnyEventType(row.get("ReferenceType", UUID.class)),
        Arrays.stream(row.get("LastTypes", String.class).split(","))
            .<EventType<?, ?>>map(id -> resolved.requireAnyEventType(UUID.fromString(id)))
            .toList(),
        DataType.uuid().unmarshal(row.get("IndexKey", byte[].class)),
        row.get("CorrelationId", String.class)
    );
  }

  private <T> Change.ConditionalTrigger<T> create(
      UUID id,
      EventReference triggerEvent,
      EntityType entityType,
      UUID entityId,
      EventType<T, ?> type,
      byte[] data,
      ZonedDateTime timestamp,
      EventType<?, ?> referenceType,
      List<EventType<?, ?>> lastTypes,
      UUID indexKey,
      String correlationId
  ) {
    return new Change.ConditionalTrigger<>(
        id,
        triggerEvent,
        entityType,
        entityId,
        type,
        data != null ? type.inputDataType().unmarshal(data) : null,
        timestamp,
        referenceType,
        lastTypes,
        indexKey,
        correlationId
    );
  }

}
