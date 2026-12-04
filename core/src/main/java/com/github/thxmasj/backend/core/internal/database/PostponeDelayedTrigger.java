package com.github.thxmasj.backend.core.internal.database;

import com.github.thxmasj.backend.core.database.DatabaseClient;
import java.time.LocalDateTime;
import java.util.UUID;
import reactor.core.publisher.Mono;

/// Postpones a delayed trigger which was held back, as its event may be accepted shortly, to a next attempt of its
/// own, and takes back the attempt that taking the trigger counted, so that holding it back doesn't grow its backoff
public class PostponeDelayedTrigger {

  private final DatabaseClient databaseClient;
  private final String sql;

  /// @param sql the SQL setting the deadline of the delayed trigger of an entity with an event number to its next
  ///            attempt, and decrementing its attempt
  public PostponeDelayedTrigger(DatabaseClient databaseClient, String sql) {
    this.databaseClient = databaseClient;
    this.sql = sql;
  }

  public Mono<Integer> execute(UUID entityId, int eventNumber, LocalDateTime nextAttemptAt) {
    return databaseClient.sql(sql)
        .name("PostponeDelayedTrigger")
        .bind("entityId", entityId)
        .bind("eventNumber", eventNumber)
        .bind("nextAttemptAt", nextAttemptAt)
        .update();
  }
}
