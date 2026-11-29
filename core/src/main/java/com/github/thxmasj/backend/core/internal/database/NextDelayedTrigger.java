package com.github.thxmasj.backend.core.internal.database;

import static java.lang.String.format;

import com.github.thxmasj.backend.core.DelaySpecification;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.core.database.MappingFailure;
import com.github.thxmasj.backend.core.internal.ResolvedEntityTypes;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.UUID;
import reactor.core.publisher.Mono;

public class NextDelayedTrigger {

  private final DatabaseClient databaseClient;
  private final Clock clock;
  private final String sql;
  private final ResolvedEntityTypes resolved;

  /// @param sql the SQL selecting the delayed trigger with the earliest passed deadline, if any, and postponing its
  ///            deadline to its next attempt
  public NextDelayedTrigger(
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

  public Mono<? extends DelayedTrigger<?>> execute(DelaySpecification backoff) {
    return databaseClient.sql(sql)
        .name("NextDelayedTrigger")
        .bind("now", ZonedDateTime.now(clock).toLocalDateTime())
        .bind("maximumBackoff", backoff.maximum().toSeconds())
        .bind("minimumBackoff", backoff.minimum().toSeconds())
        .bind("backoffPowerBase", backoff.powerBase())
        .map(row -> {
          UUID entityTypeId = row.get("EntityTypeId", UUID.class);
          EntityType entityType = resolved.entityTypesById().get(entityTypeId);
          if (entityType == null)
            throw new MappingFailure(format("No entity type for id %s of the delayed trigger of entity %s", entityTypeId, row.get("EntityId", UUID.class)));
          // The ids of event types are unique within an entity type only
          UUID eventTypeId = row.get("Type", UUID.class);
          EventType<?, ?> eventType = resolved.eventType(entityType, eventTypeId);
          if (eventType == null)
            throw new MappingFailure(format("No event type for type id %s in entity type %s", eventTypeId, entityType.name()));
          byte[] rawData = row.get("Data", byte[].class);
          return create(
                  row.get("EntityId", UUID.class),
                  entityType,
                  row.get("EventNumber", Integer.class),
                  eventType,
                  rawData,
                  ZonedDateTime.of(row.get("NextAttemptAt", LocalDateTime.class), clock.getZone()),
                  row.get("CorrelationId", String.class)
          );
        })
        .one();
  }

  private <T> DelayedTrigger<T> create(
          UUID entityId,
          EntityType entityType,
          int eventNumber,
          EventType<T, ?> eventType,
          byte[] data,
          ZonedDateTime nextAttemptAt,
          String correlationId
  ) {
    return new DelayedTrigger<>(
        entityId,
        entityType,
        eventNumber,
        eventType,
        data != null ? eventType.inputDataType().unmarshal(data) : null,
        nextAttemptAt,
        correlationId
    );
  }

}
