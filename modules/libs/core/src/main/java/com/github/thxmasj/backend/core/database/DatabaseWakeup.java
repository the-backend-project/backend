package com.github.thxmasj.backend.core.database;

import com.zaxxer.hikari.HikariDataSource;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

/// The wake-up of a database which may be paused, such as a serverless Azure SQL database, which pauses after a period
/// without connections and takes about a minute to resume. Built with [DataSourceBuilder#buildWaking(Duration, Clock)],
/// it holds a connection pool which doesn't connect when it is built, so that an application can start, and listen,
/// while the database is paused. A thread of its own connects until the database answers, which is what resumes it.
///
/// Until the database has answered, a connection is waited for 2 seconds only, rather than Hikari's default of 30, so
/// that the workers of a state machine don't sit waiting for one and hold up its closing. Once it has answered, the
/// pool waits the default 30 seconds.
///
/// Build the state machine on [#dataSource()] with a builder that names the database, so that building it doesn't
/// connect to find out which database it is, and without a schema data source, as creating the schema connects too:
///
/// ```java
/// DatabaseWakeup wakeup = new DataSourceBuilder(database, config).buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
/// StateMachine stateMachine = StateMachine.builder(entityTypes, database, database.client(wakeup.dataSource()), schemaName).build();
/// ```
///
/// The state machine closes the pool when it is closed, which also stops the thread.
public final class DatabaseWakeup implements AutoCloseable {

  /// How long a connection is waited for until the database has answered
  static final Duration WAKING_CONNECTION_TIMEOUT = Duration.ofSeconds(2);

  /// How long a connection is waited for once the database has answered, Hikari's default
  static final Duration AWAKE_CONNECTION_TIMEOUT = Duration.ofSeconds(30);

  private static final Duration RETRY_INTERVAL = Duration.ofSeconds(1);

  /// On stderr by default, apart from the events an application may write to stdout
  private static final Logger logger = System.getLogger(DatabaseWakeup.class.getName());

  private final HikariDataSource pool;
  private final Duration expected;
  private final Clock clock;
  private final Instant started;
  private final CountDownLatch answered = new CountDownLatch(1);
  private final Thread thread;
  private volatile boolean closed;

  /// Starts connecting to the database of the pool, which is built not to connect when it is built (see
  /// [DataSourceBuilder#buildWaking(Duration, Clock)])
  DatabaseWakeup(HikariDataSource pool, Duration expected, Clock clock) {
    this.pool = pool;
    this.expected = expected;
    this.clock = clock;
    this.started = clock.instant();
    this.thread = Thread.ofPlatform().name("database-wake-up").daemon().start(this::wake);
  }

  /// The connection pool, which is closed with the state machine it is given to
  public DataSource dataSource() {
    return pool;
  }

  /// Whether the database has answered
  public boolean isAwake() {
    return answered.getCount() == 0;
  }

  /// Waits up to the timeout for the database to answer, e.g. before the application listens, so that an ordinary cold
  /// start, where the database is up, answers every request as usual
  ///
  /// @return whether the database has answered. If the thread is interrupted, whether it had answered then, with the
  ///         thread's interrupt status set again.
  public boolean await(Duration timeout) {
    try {
      return answered.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return isAwake();
    }
  }

  /// How much longer the database is expected to take to answer: the expected time given to
  /// [DataSourceBuilder#buildWaking(Duration, Clock)] less the time since then, and zero once it has passed or the
  /// database has answered
  public Duration remaining() {
    if (isAwake())
      return Duration.ZERO;
    Duration remaining = expected.minus(Duration.between(started, clock.instant()));
    return remaining.isNegative() ? Duration.ZERO : remaining;
  }

  /// Stops connecting to the database, if it hasn't answered yet. The pool is left open, for the state machine to
  /// close: closing the pool stops the thread as well.
  @Override
  public void close() {
    closed = true;
    thread.interrupt();
  }

  private void wake() {
    int failures = 0;
    while (!stopped()) {
      try (Connection _ = pool.getConnection()) {
        pool.getHikariConfigMXBean().setConnectionTimeout(AWAKE_CONNECTION_TIMEOUT.toMillis());
        answered.countDown();
        if (failures > 0)
          logger.log(Level.INFO, "The database answered after {0} ms", String.valueOf(Duration.between(started, clock.instant()).toMillis()));
        return;
      } catch (SQLException | RuntimeException e) {
        if (stopped())
          return;
        if (failures++ == 0)
          logger.log(Level.INFO, "Waiting for the database to answer: {0}", e.getMessage());
        try {
          Thread.sleep(RETRY_INTERVAL);
        } catch (InterruptedException _) {
          return;
        }
      }
    }
  }

  private boolean stopped() {
    return closed || pool.isClosed();
  }

}
