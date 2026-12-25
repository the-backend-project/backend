package com.github.thxmasj.backend.core.database;

import static java.util.Objects.requireNonNull;

import com.github.thxmasj.backend.core.database.DatabaseClient.Config;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.HikariPool;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import javax.sql.DataSource;

public class DataSourceBuilder {

  private final Database database;
  private final Config config;

  public DataSourceBuilder(Database database, Config config) {
    this.database = database;
    this.config = config;
  }

  public DataSource build() {
    return database.dataSource(config);
  }

  /// A connection pool, which retries the first connection for up to 90 seconds before it is returned, so that an
  /// application waits for a database that is still starting. See [#buildWaking(Duration, Clock)] for one which
  /// doesn't wait.
  public DataSource buildPooled() {
    return hikariDataSource(config, build());
  }

  /// A connection pool which doesn't connect when it is built, with the wake-up of its database, which connects until
  /// the database answers, so that an application can start while the database is paused (see [DatabaseWakeup])
  ///
  /// @param expected how long the database is expected to take to answer, which [DatabaseWakeup#remaining()] counts
  ///                 down from, e.g. a minute for a paused serverless Azure SQL database
  public DatabaseWakeup buildWaking(Duration expected, Clock clock) {
    HikariDataSource pool = new HikariDataSource();
    pool.setMaximumPoolSize(config.maximumPoolSize());
    pool.setDataSource(build());
    // Doesn't connect when the pool starts, but on the first connection asked for
    pool.setInitializationFailTimeout(-1);
    // Keeps Hikari's connection timeout, which it also gives the data source as its login timeout. The wake-up limits
    // the wait for a connection until the database has answered instead.
    return new DatabaseWakeup(pool, requireNonNull(expected, "expected"), requireNonNull(clock, "clock"));
  }

  // Configured directly rather than through a separate HikariConfig, which HikariDataSource would copy reflectively
  private HikariDataSource hikariDataSource(Config config, DataSource dataSource) {
    HikariDataSource hikariDataSource = new HikariDataSource();
    hikariDataSource.setMaximumPoolSize(config.maximumPoolSize());
    hikariDataSource.setDataSource(dataSource);
    // Keep retrying the first connection instead of failing at once, so services wait for the database to come up
    hikariDataSource.setInitializationFailTimeout(Duration.ofSeconds(90).toMillis());
    // The pool starts on the first connection. Start it now, as the HikariDataSource(HikariConfig) constructor does.
    try (Connection _ = hikariDataSource.getConnection()) {
      return hikariDataSource;
    } catch (SQLException | HikariPool.PoolInitializationException e) {
      hikariDataSource.close();
      throw new RuntimeException(
          "Failed to create Hikari data source for database " + config.name() + " on " + config.host() + ":"
              + config.port() + " as " + config.user() + ": " + e.getMessage(),
          e
      );
    }
  }

}
