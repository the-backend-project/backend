package com.github.thxmasj.backend.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

public class MigrationTest {

  private static Map<String, String> env(String... keysAndValues) {
    var env = new HashMap<>(Map.of(
        "DATABASE_HOST", "localhost", "DATABASE_NAME", "work",
        "DATABASE_USER", "admin", "DATABASE_PASSWORD", "secret",
        "DATABASE_ROLE", "app"
    ));
    for (int i = 0; i < keysAndValues.length; i += 2)
      env.put(keysAndValues[i], keysAndValues[i + 1]);
    return env;
  }

  @Test
  public void whenConfiguredThenOnlyTheSettingsOfTheDatabaseAreRead() {
    var config = Migration.Config.fromEnvironment(env("ISSUER", "not a URL", "PORT", "not a number"), "orders");
    assertThat(config.database()).isEqualTo("mssql");
    assertThat(config.databaseConfig().user()).isEqualTo("admin");
    assertThat(config.schema()).isEqualTo("orders");
    assertThat(config.role()).isEqualTo("app");
    assertThat(config.timeout()).isEqualTo(Migration.DefaultTimeout);
    assertThat(Migration.DefaultTimeout).isLessThan(Duration.ofSeconds(200));
  }

  @Test
  public void whenSchemaAndTimeoutGivenThenUsed() {
    var config = Migration.Config.fromEnvironment(env("DATABASE_SCHEMA", "other", "MIGRATE_TIMEOUT_SECONDS", "60"), "orders");
    assertThat(config.schema()).isEqualTo("other");
    assertThat(config.timeout()).isEqualTo(Duration.ofSeconds(60));
  }

  @Test
  public void whenRoleOrValidTimeoutMissingThenFails() {
    var env = env();
    env.remove("DATABASE_ROLE");
    assertThatThrownBy(() -> Migration.Config.fromEnvironment(env, "orders"))
        .hasMessage("Environment variable DATABASE_ROLE is required for migration");
    assertThatThrownBy(() -> Migration.Config.fromEnvironment(env("MIGRATE_TIMEOUT_SECONDS", "3m"), "orders"))
        .hasMessageContaining("MIGRATE_TIMEOUT_SECONDS");
    assertThatThrownBy(() -> Migration.Config.fromEnvironment(env("MIGRATE_TIMEOUT_SECONDS", "0"), "orders"))
        .hasMessageContaining("MIGRATE_TIMEOUT_SECONDS");
  }

  @Test
  public void whenDatabaseUnavailableThenTriedAgainUntilItIs() {
    var database = new FakeDatabase(3, new SQLException("The database is resuming", "08S01"));
    List<String> steps = new ArrayList<>();
    Migration.migrate(database, null, config(Duration.ofSeconds(10)), List.of(step(steps, "granted")), Duration.ofMillis(5));
    assertThat(database.attempts).hasValue(4);
    assertThat(steps).containsExactly("granted");
  }

  @Test
  public void whenStepFailsWithDatabaseUnavailableThenTriedAgain() {
    var database = new FakeDatabase(0, null);
    AtomicInteger stepAttempts = new AtomicInteger();
    Migration.Step step = (_, _, _) -> stepAttempts.incrementAndGet() == 1
        ? Mono.error(new SQLTransientConnectionException("Connection lost"))
        : Mono.just("granted");
    Migration.migrate(database, null, config(Duration.ofSeconds(10)), List.of(step), Duration.ofMillis(5));
    assertThat(stepAttempts).hasValue(2);
  }

  @Test
  public void whenOtherErrorThenFailsAtOnce() {
    var database = new FakeDatabase(Integer.MAX_VALUE, new SQLException("Checksum differs", "S0001"));
    List<String> steps = new ArrayList<>();
    assertThatThrownBy(() -> Migration.migrate(database, null, config(Duration.ofSeconds(10)), List.of(step(steps, "granted")), Duration.ofMillis(5)))
        .hasMessageContaining("Checksum differs");
    assertThat(database.attempts).hasValue(1);
    assertThat(steps).isEmpty();
  }

  @Test
  public void whenDatabaseUnavailableUntilTimeoutThenFailsWithWhy() {
    var database = new FakeDatabase(Integer.MAX_VALUE, new SQLException("The database is resuming", "08S01"));
    assertThatThrownBy(() -> Migration.migrate(database, null, config(Duration.ofSeconds(1)), List.of(), Duration.ofMillis(5)))
        .hasMessage("Migration of schema orders did not finish within 1 s, as the database was unavailable: The database is resuming")
        .hasCauseInstanceOf(SQLException.class);
    assertThat(database.attempts.get()).isGreaterThan(1);
  }

  @Test
  public void whenConnectionErrorThenUnavailableByDefault() {
    var database = new FakeDatabase(0, null);
    assertThat(database.isUnavailable(new SQLException("Connection refused", "08001"))).isTrue();
    assertThat(database.isUnavailable(new RuntimeException(new SQLTransientConnectionException("Pool exhausted")))).isTrue();
    assertThat(database.isUnavailable(new RuntimeException("Failed", new SQLException("Login failed", "28000")))).isFalse();
    assertThat(database.isUnavailable(new SQLException("No SQLState"))).isFalse();
    assertThat(database.isUnavailable(new IllegalStateException())).isFalse();
  }

  private static Migration.Config config(Duration timeout) {
    return new Migration.Config("fake", null, "orders", "app", timeout);
  }

  private static Migration.Step step(List<String> done, String what) {
    return (_, _, _) -> Mono.fromCallable(() -> {
      done.add(what);
      return what;
    });
  }

  /// Fails to create the schema with the error the given number of times, and then creates it
  private static final class FakeDatabase implements Database {

    final AtomicInteger attempts = new AtomicInteger();
    private final int failures;
    private final Exception error;

    FakeDatabase(int failures, Exception error) {
      this.failures = failures;
      this.error = error;
    }

    @Override
    public Mono<Integer> createSchema(DataSource schemaDataSource, String schemaName, String role) {
      return Mono.defer(() -> attempts.incrementAndGet() <= failures ? Mono.error(error) : Mono.just(1));
    }

    @Override
    public String name() {
      return "fake";
    }

    @Override
    public boolean isProduct(String productName) {
      return false;
    }

    @Override
    public DataSource dataSource(DatabaseClient.Config config) {
      throw new UnsupportedOperationException();
    }

    @Override
    public DatabaseClient client(DataSource dataSource) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Mono<Void> grantRead(DataSource schemaDataSource, String schemaName, String role) {
      throw new UnsupportedOperationException();
    }

  }

}
