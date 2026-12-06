package com.github.thxmasj.backend.core.internal.database;

import com.github.thxmasj.backend.core.database.DatabaseClient;
import java.time.LocalDateTime;
import java.util.UUID;
import reactor.core.publisher.Mono;

/// Deletes a delayed trigger which a worker took, which isn't fired again
public class DeleteDelayedTrigger {

  private final DatabaseClient databaseClient;
  private final String sql;

  /// @param sql the SQL deleting the delayed trigger of an entity with an event number and a deadline
  public DeleteDelayedTrigger(DatabaseClient databaseClient, String sql) {
    this.databaseClient = databaseClient;
    this.sql = sql;
  }

  /// Completes with the number of triggers deleted. The deadline is the one taking the trigger gave it (see
  /// [DelayedTrigger#nextAttemptAt()]), so that a trigger which replaced it since with the same number, or which
  /// another instance has taken again, isn't deleted.
  public Mono<Integer> execute(UUID entityId, int eventNumber, LocalDateTime deadline) {
    return databaseClient.sql(sql)
        .name("DeleteDelayedTrigger")
        .bind("entityId", entityId)
        .bind("eventNumber", eventNumber)
        .bind("deadline", deadline)
        .update();
  }
}
