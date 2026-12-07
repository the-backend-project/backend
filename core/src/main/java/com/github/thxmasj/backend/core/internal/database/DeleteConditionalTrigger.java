package com.github.thxmasj.backend.core.internal.database;

import com.github.thxmasj.backend.core.database.DatabaseClient;
import java.util.UUID;
import reactor.core.publisher.Mono;

/// Deletes a conditional trigger whose event was rejected, which isn't fired again
public class DeleteConditionalTrigger {

  private final DatabaseClient databaseClient;
  private final String sql;

  /// @param sql the SQL deleting the conditional trigger with an id
  public DeleteConditionalTrigger(DatabaseClient databaseClient, String sql) {
    this.databaseClient = databaseClient;
    this.sql = sql;
  }

  /// Completes with the number of triggers deleted: 0 if another transaction deleted it first
  public Mono<Integer> execute(UUID id) {
    return databaseClient.sql(sql)
        .name("DeleteConditionalTrigger")
        .bind("id", id)
        .update();
  }
}
