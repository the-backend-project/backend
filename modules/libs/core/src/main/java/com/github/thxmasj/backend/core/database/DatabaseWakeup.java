package com.github.thxmasj.backend.core.database;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.io.PrintWriter;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLTransientConnectionException;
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
/// Until the database has answered, a connection asked of [#dataSource()] waits at most 2 seconds for it to answer,
/// and then fails, rather than waiting Hikari's 30 seconds for the pool, so that the workers of a state machine don't
/// sit waiting for one and hold up its closing. Once it has answered, a connection is taken from the pool as usual. The
/// pool itself keeps Hikari's timeouts, so a connection it opens, also after the database has answered, has as long to
/// log in as one of [DataSourceBuilder#buildPooled()].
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

  /// How long a connection asked of [#dataSource()] waits for the database to answer, until it has
  static final Duration WAKING_WAIT = Duration.ofSeconds(2);

  private static final Duration RETRY_INTERVAL = Duration.ofSeconds(1);

  /// How often [#await(Duration)] looks at the pool, in case the wake-up is closed
  private static final Duration POLL_INTERVAL = Duration.ofMillis(100);

  /// On stderr by default, apart from the events an application may write to stdout
  private static final Logger logger = System.getLogger(DatabaseWakeup.class.getName());

  private final HikariDataSource pool;
  private final DataSource dataSource;
  private final Duration expected;
  private final Clock clock;
  private final Instant started;
  private final CountDownLatch answered = new CountDownLatch(1);
  /// Counted down once the first attempt to connect has started the pool, which Hikari does without a lock that
  /// closing the pool takes, so that the pool is closed only after that
  private final CountDownLatch poolStarted = new CountDownLatch(1);
  private final Thread thread;
  private volatile boolean closed;
  /// Whether the state machine has closed the pool, which, until the database has answered, is shut down on a thread
  /// of its own
  private volatile boolean poolClosed;

  /// Starts connecting to the database of the pool, which is built not to connect when it is built (see
  /// [DataSourceBuilder#buildWaking(Duration, Clock)])
  DatabaseWakeup(HikariDataSource pool, Duration expected, Clock clock) {
    this.pool = pool;
    this.dataSource = new Waiting();
    this.expected = expected;
    this.clock = clock;
    this.started = clock.instant();
    this.thread = Thread.ofPlatform().name("database-wake-up").daemon().start(this::wake);
  }

  /// The connection pool, which waits a short time only for the database until it has answered, and which is closed
  /// with the state machine it is given to
  public DataSource dataSource() {
    return dataSource;
  }

  /// Whether the database has answered. Once the wake-up is closed before that, whether the pool has a connection,
  /// which it opens by itself once the database answers.
  public boolean isAwake() {
    if (answered.getCount() == 0)
      return true;
    if (closed && hasConnection()) {
      answered.countDown();
      return true;
    }
    return false;
  }

  /// Waits up to the timeout for the database to answer, e.g. before the application listens, so that an ordinary cold
  /// start, where the database is up, answers every request as usual
  ///
  /// @return whether the database has answered. If the thread is interrupted, whether it had answered then, with the
  ///         thread's interrupt status set again.
  public boolean await(Duration timeout) {
    long deadline = System.nanoTime() + timeout.toNanos();
    try {
      // The wake-up may be closed while waiting, after which nothing counts down, so the pool is looked at now and then
      for (long left = deadline - System.nanoTime(); ; left = deadline - System.nanoTime()) {
        if (isAwake())
          return true;
        if (left <= 0)
          return false;
        if (answered.await(Math.min(left, POLL_INTERVAL.toNanos()), TimeUnit.NANOSECONDS))
          return true;
      }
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
  /// close: closing the pool stops the thread as well. The pool goes on opening connections by itself, and
  /// [#isAwake()] tells when it has one.
  @Override
  public void close() {
    closed = true;
    thread.interrupt();
  }

  private boolean hasConnection() {
    HikariPoolMXBean poolBean = pool.getHikariPoolMXBean();
    return poolBean != null && !poolClosed && !pool.isClosed() && poolBean.getTotalConnections() > 0;
  }

  private void wake() {
    try {
      connect();
    } finally {
      poolStarted.countDown();
    }
  }

  private void connect() {
    int failures = 0;
    // The first attempt is made even if the wake-up is closed already, as it starts the pool, which goes on opening
    // connections by itself. A pool built without a configuration of its own starts on the first connection asked for.
    while (true) {
      Connection connection;
      try {
        connection = pool.getConnection();
      } catch (SQLException | RuntimeException e) {
        poolStarted.countDown();
        if (stopped())
          return;
        if (failures++ == 0)
          logger.log(Level.INFO, "Waiting for the database to answer: {0}", e.getMessage());
        try {
          Thread.sleep(RETRY_INTERVAL);
        } catch (InterruptedException _) {
          return;
        }
        continue;
      }
      poolStarted.countDown();
      try (connection) {
        answered.countDown();
        if (failures > 0)
          logger.log(Level.INFO, "The database answered after {0} ms", String.valueOf(Duration.between(started, clock.instant()).toMillis()));
      } catch (SQLException e) {
        // Returned to the pool, which closes it if it is broken
      }
      return;
    }
  }

  private boolean stopped() {
    return closed || poolClosed || pool.isClosed();
  }

  /// The pool, whose connections wait for the database to answer for [#WAKING_WAIT] at most until it has, and which
  /// closes the pool when it is closed, without waiting for it until the database has answered
  private final class Waiting implements DataSource, AutoCloseable {

    @Override
    public Connection getConnection() throws SQLException {
      awaitAnswer();
      return pool.getConnection();
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
      awaitAnswer();
      return pool.getConnection(username, password);
    }

    private void awaitAnswer() throws SQLException {
      if (poolClosed)
        throw new SQLException("The connection pool is closed");
      if (!pool.isClosed() && !await(WAKING_WAIT))
        throw new SQLTransientConnectionException("The database hasn't answered yet, as it may be waking up");
    }

    /// Closes the pool. Until the database has answered, the pool is shut down on a thread of its own, as Hikari waits
    /// for a connection being opened for up to the login timeout, 30 seconds, which would hold up closing the state
    /// machine while the database is asleep.
    @Override
    public void close() {
      // Before the pool is marked closed, after which it is no longer looked at for a connection
      boolean awake = isAwake();
      poolClosed = true;
      if (awake) {
        pool.close();
        return;
      }
      // Cuts short the first attempt to connect, which starts the pool, and closes the pool once it has
      thread.interrupt();
      Thread.ofPlatform().name("database-wake-up-close").daemon().start(() -> {
        try {
          poolStarted.await();
        } catch (InterruptedException _) {
          Thread.currentThread().interrupt();
        }
        pool.close();
      });
    }

    @Override
    public PrintWriter getLogWriter() throws SQLException {
      return pool.getLogWriter();
    }

    @Override
    public void setLogWriter(PrintWriter out) throws SQLException {
      pool.setLogWriter(out);
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
      pool.setLoginTimeout(seconds);
    }

    @Override
    public int getLoginTimeout() throws SQLException {
      return pool.getLoginTimeout();
    }

    @Override
    public java.util.logging.Logger getParentLogger() throws SQLFeatureNotSupportedException {
      return pool.getParentLogger();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
      return iface.isInstance(this) ? iface.cast(this) : pool.unwrap(iface);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) throws SQLException {
      return iface.isInstance(this) || pool.isWrapperFor(iface);
    }
  }

}
