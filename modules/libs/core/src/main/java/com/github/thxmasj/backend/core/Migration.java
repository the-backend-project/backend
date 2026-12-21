package com.github.thxmasj.backend.core;

import com.github.thxmasj.backend.core.database.DataSourceBuilder;
import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.core.internal.Debug;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/// The migrate admin process of an app: creates or verifies the app's schema, for the role which the app's user is
/// member of, takes the app's extra steps, and exits (see [Database#createSchema(DataSource, String, String)]). An app
/// runs it from its main method, for its `migrate` command:
///
/// ```java
/// case "migrate" -> Migration.run(System.getenv(), "orders");
/// ```
///
/// It waits for a database that is not available yet, such as a serverless Azure SQL database that resumes from
/// auto-pause on the first connection, by trying again as long as the database answers that it is unavailable (see
/// [Database#isUnavailable(Throwable)]), until the migration's timeout.
public final class Migration {

  /// The total time a migration may take by default, waiting for the database included. It is below the 200 seconds
  /// that deploy-azure gives the migrate admin process.
  static final Duration DefaultTimeout = Duration.ofSeconds(180);

  private static final Duration FirstBackoff = Duration.ofSeconds(1);
  private static final Duration MaxBackoff = Duration.ofSeconds(10);

  private Migration() {}

  /// What a migration is configured with, by environment variables (12-factor III). Only the database's settings are
  /// read, so that the app's other settings and secrets are neither needed nor checked.
  ///
  /// @param database       the name of the database, `mssql` or `pgsql`
  /// @param databaseConfig how to connect to the database, as a user allowed to create schemas
  /// @param schema         the schema to create or verify
  /// @param role           the role given access to the schema, which the app's user is member of
  /// @param timeout        the total time the migration may take, waiting for the database included
  public record Config(String database, DatabaseClient.Config databaseConfig, String schema, String role, Duration timeout) {

    /// Reads the configuration from the environment variables:
    ///
    /// - `DATABASE`: the name of the database, `mssql` by default
    /// - `DATABASE_*`: how to connect to it, see [DatabaseClient.Config#fromEnvironment(Map, String)]
    /// - `DATABASE_SCHEMA`: the schema, `defaultSchema` by default
    /// - `DATABASE_ROLE`: the role given access to the schema, required
    /// - `MIGRATE_TIMEOUT_SECONDS`: the total time the migration may take, 180 seconds by default
    public static Config fromEnvironment(Map<String, String> env, String defaultSchema) {
      String database = env.getOrDefault("DATABASE", "mssql");
      DatabaseClient.Config databaseConfig = DatabaseClient.Config.fromEnvironment(env, database);
      String role = env.get("DATABASE_ROLE");
      if (role == null || role.isBlank())
        throw new IllegalArgumentException("Environment variable DATABASE_ROLE is required for migration");
      Duration timeout = DefaultTimeout;
      String timeoutSeconds = env.get("MIGRATE_TIMEOUT_SECONDS");
      if (timeoutSeconds != null) {
        try {
          timeout = Duration.ofSeconds(Long.parseLong(timeoutSeconds));
        } catch (NumberFormatException e) {
          throw new IllegalArgumentException("Environment variable MIGRATE_TIMEOUT_SECONDS must be a number of seconds");
        }
        if (!timeout.isPositive())
          throw new IllegalArgumentException("Environment variable MIGRATE_TIMEOUT_SECONDS must be positive");
      }
      return new Config(database, databaseConfig, env.getOrDefault("DATABASE_SCHEMA", defaultSchema), role, timeout);
    }

  }

  /// A step an app takes after its schema is created or verified, such as granting the role read access to another
  /// schema. A step is tried again with the creation if the database is unavailable, so it must be safe to repeat.
  @FunctionalInterface
  public interface Step {

    /// Takes the step, as the user of the configuration
    ///
    /// @return what was done, which is printed
    Mono<String> run(Database database, DataSource dataSource, Config config);

  }

  /// Runs the migration as the migrate admin process of an app, as [#migrate(Map, String, Step...)] does. Exits the
  /// process with status 1 if the configuration is invalid or the migration fails, after writing the error to stdout,
  /// and returns if it succeeds.
  public static void run(Map<String, String> env, String defaultSchema, Step... steps) {
    try {
      migrate(env, defaultSchema, steps);
    } catch (RuntimeException e) {
      Debug.log("Migration failed: " + e.getMessage(), e);
      System.exit(1);
    }
  }

  /// Creates the schema if it does not exist, and fails if it exists with a different structure, then takes the steps,
  /// trying again while the database is unavailable, and prints what was done
  ///
  /// @param env           the environment variables, see [Config#fromEnvironment(Map, String)]
  /// @param defaultSchema the app's default schema, e.g. `orders`
  /// @param steps         the steps the app takes after creating its schema
  /// @throws RuntimeException if the configuration is invalid, or the migration fails or does not finish within the
  ///                          configuration's timeout
  public static void migrate(Map<String, String> env, String defaultSchema, Step... steps) {
    Config config = Config.fromEnvironment(env, defaultSchema);
    Database database = Database.named(config.database());
    migrate(database, new DataSourceBuilder(database, config.databaseConfig()).build(), config, List.of(steps), FirstBackoff);
  }

  static void migrate(Database database, DataSource dataSource, Config config, List<Step> steps, Duration firstBackoff) {
    long t0 = System.nanoTime();
    // The error the database was unavailable with, to say why the migration timed out
    AtomicReference<Throwable> unavailable = new AtomicReference<>();
    Mono<Void> migration = database.createSchema(dataSource, config.schema(), config.role()).then();
    for (Step step : steps)
      migration = migration.then(Mono.defer(() -> step.run(database, dataSource, config)).doOnNext(Debug::log)).then();
    try {
      migration
          .retryWhen(Retry.backoff(Long.MAX_VALUE, firstBackoff)
              .maxBackoff(MaxBackoff)
              .filter(database::isUnavailable)
              .doBeforeRetry(signal -> {
                unavailable.set(signal.failure());
                Debug.log("Database unavailable, trying again: " + signal.failure().getMessage());
              }))
          .timeout(config.timeout())
          .block();
    } catch (RuntimeException e) {
      if (e.getCause() instanceof TimeoutException)
        throw new IllegalStateException(
            "Migration of schema " + config.schema() + " did not finish within " + config.timeout().toSeconds() + " s"
                + (unavailable.get() != null ? ", as the database was unavailable: " + unavailable.get().getMessage() : ""),
            unavailable.get()
        );
      throw e;
    }
    Debug.log("Migrated schema " + config.schema() + " after " + Duration.ofNanos(System.nanoTime() - t0).toMillis() + " ms");
  }

}
