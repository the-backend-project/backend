package com.github.thxmasj.backend.core.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.intThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.thxmasj.backend.core.database.DatabaseClient.Config;
import com.github.thxmasj.backend.core.database.DatabaseClient.Config.Authentication;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/// The wake-up of a database which doesn't answer at first, as a paused database doesn't while it resumes, with a data
/// source whose connections fail until it is told to answer
public class DatabaseWakeupTest {

  private static final Config config = new Config("localhost", 1, "work", "user", "password", true, 2, Duration.ofSeconds(5), Authentication.SqlPassword);

  /// A data source whose connections fail until the database answers, counting the attempts
  static final class Paused {

    final AtomicBoolean answers = new AtomicBoolean();
    final AtomicInteger attempts = new AtomicInteger();
    final DataSource dataSource = mock(DataSource.class);
    /// How long Hikari takes to start the pool, as it gives the data source its login timeout while it does
    volatile Duration startTime = Duration.ZERO;

    Paused() throws SQLException {
      this(Duration.ZERO);
    }

    /// @param connectTime how long a connection takes to fail while the database doesn't answer
    Paused(Duration connectTime) throws SQLException {
      // Remembers the login timeout, as a driver does, which Hikari gives it and waits for when the pool is closed
      var loginTimeout = new AtomicInteger();
      doAnswer(invocation -> {
        sleepKeepingInterrupt(startTime);
        loginTimeout.set(invocation.getArgument(0));
        return null;
      }).when(dataSource).setLoginTimeout(anyInt());
      when(dataSource.getLoginTimeout()).thenAnswer(_ -> loginTimeout.get());
      when(dataSource.getConnection()).thenAnswer(_ -> {
        attempts.incrementAndGet();
        if (!answers.get()) {
          Thread.sleep(connectTime);
          throw new SQLException("The database is resuming");
        }
        Connection connection = mock(Connection.class);
        when(connection.isValid(anyInt())).thenReturn(true);
        when(connection.getAutoCommit()).thenReturn(true);
        return connection;
      });
    }

    DataSourceBuilder builder() {
      return new DataSourceBuilder(database(dataSource), config);
    }
  }

  /// A clock which stands still until moved
  static final class TestClock extends Clock {

    private volatile Instant instant = Instant.parse("2026-12-25T10:00:00Z");

    void advance(Duration duration) {
      instant = instant.plus(duration);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Instant instant() {
      return instant;
    }
  }

  @Test
  public void buildsThePoolWithoutWaitingAndTellsWhenTheDatabaseHasAnswered() throws Exception {
    var paused = new Paused();
    var clock = new TestClock();
    try (DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), clock);
         var dataSource = (AutoCloseable) wakeup.dataSource()) {
      assertThat(wakeup.isAwake()).isFalse();
      assertThat(wakeup.await(Duration.ofMillis(1500))).isFalse();
      assertThat(paused.attempts.get()).isPositive();

      assertThat(wakeup.remaining()).isEqualTo(Duration.ofSeconds(60));
      clock.advance(Duration.ofSeconds(45));
      assertThat(wakeup.remaining()).isEqualTo(Duration.ofSeconds(15));
      clock.advance(Duration.ofSeconds(20));
      assertThat(wakeup.remaining()).isEqualTo(Duration.ZERO);

      paused.answers.set(true);
      assertThat(wakeup.await(Duration.ofSeconds(10))).isTrue();
      assertThat(wakeup.isAwake()).isTrue();
      assertThat(wakeup.remaining()).isEqualTo(Duration.ZERO);
      try (Connection _ = wakeup.dataSource().getConnection()) {
        // Taken from the pool
      }
    }
  }

  /// The pool keeps Hikari's connection timeout, which it gives the data source as its login timeout, so a connection
  /// it opens has as long to log in as one of a pool of buildPooled, while a connection asked for until the database
  /// has answered waits a short time only
  @Test
  public void waitsAShortTimeForAConnectionUntilTheDatabaseHasAnsweredWithoutShorteningTheLoginTimeout() throws Exception {
    var paused = new Paused();
    try (DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
         var dataSource = (AutoCloseable) wakeup.dataSource()) {
      long start = System.nanoTime();
      assertThatThrownBy(() -> wakeup.dataSource().getConnection())
          .isInstanceOf(SQLTransientConnectionException.class)
          .hasMessage("The database hasn't answered yet, as it may be waking up");
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(DatabaseWakeup.WAKING_WAIT, DatabaseWakeup.WAKING_WAIT.plusSeconds(1));
      HikariDataSource pool = wakeup.dataSource().unwrap(HikariDataSource.class);
      assertThat(pool.getConnectionTimeout()).isEqualTo(Duration.ofSeconds(30).toMillis());
      verify(paused.dataSource, atLeastOnce()).setLoginTimeout(30);
      verify(paused.dataSource, never()).setLoginTimeout(intThat(seconds -> seconds < 30));
    }
  }

  @Test
  public void answersAtOnceWhenTheDatabaseIsUp() throws Exception {
    var paused = new Paused();
    paused.answers.set(true);
    try (DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
         var dataSource = (AutoCloseable) wakeup.dataSource()) {
      assertThat(wakeup.await(Duration.ofSeconds(10))).isTrue();
    }
  }

  /// The pool goes on opening connections by itself, so the wake-up tells when the database has answered after it is
  /// closed, and an inbox stops showing the wake-up page
  @Test
  public void tellsThatTheDatabaseHasAnsweredAfterTheWakeupIsClosed() throws Exception {
    var paused = new Paused();
    DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
    try (var dataSource = (AutoCloseable) wakeup.dataSource()) {
      assertThat(wakeup.await(Duration.ofMillis(500))).isFalse();
      wakeup.close();
      assertThat(wakeup.isAwake()).isFalse();
      paused.answers.set(true);
      assertThat(wakeup.await(Duration.ofSeconds(15))).isTrue();
      assertThat(wakeup.isAwake()).isTrue();
      assertThat(wakeup.remaining()).isEqualTo(Duration.ZERO);
      try (Connection _ = wakeup.dataSource().getConnection()) {
        // Taken from the pool
      }
    }
  }

  /// A pool which has opened a connection by itself after the wake-up was closed is closed before the state machine's
  /// closing returns, even if nothing asked whether the database had answered
  @Test
  public void closesThePoolAtOnceWhenItHasAConnectionAfterTheWakeupIsClosed() throws Exception {
    var paused = new Paused();
    DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
    assertThat(wakeup.await(Duration.ofMillis(500))).isFalse();
    wakeup.close();
    paused.answers.set(true);
    HikariDataSource pool = wakeup.dataSource().unwrap(HikariDataSource.class);
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (pool.getHikariPoolMXBean().getTotalConnections() == 0 && System.nanoTime() < deadline)
      Thread.sleep(50);
    assertThat(pool.getHikariPoolMXBean().getTotalConnections()).isPositive();
    ((AutoCloseable) wakeup.dataSource()).close();
    assertThat(pool.isClosed()).isTrue();
  }

  /// The pool is started even if the wake-up is closed at once
  @Test
  public void tellsThatTheDatabaseHasAnsweredWhenTheWakeupIsClosedAtOnce() throws Exception {
    var paused = new Paused();
    DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
    wakeup.close();
    try (var dataSource = (AutoCloseable) wakeup.dataSource()) {
      paused.answers.set(true);
      assertThat(wakeup.await(Duration.ofSeconds(15))).isTrue();
      try (Connection _ = wakeup.dataSource().getConnection()) {
        // Taken from the pool
      }
    }
  }

  /// A wait which has begun when the wake-up is closed ends when the pool has a connection
  @Test
  public void endsAWaitWhenTheDatabaseAnswersAfterTheWakeupIsClosedDuringIt() throws Exception {
    var paused = new Paused();
    DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
    try (var dataSource = (AutoCloseable) wakeup.dataSource()) {
      Thread.ofVirtual().start(() -> {
        try {
          Thread.sleep(Duration.ofMillis(500));
        } catch (InterruptedException _) {
          return;
        }
        wakeup.close();
        paused.answers.set(true);
      });
      long start = System.nanoTime();
      assertThat(wakeup.await(Duration.ofSeconds(60))).isTrue();
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20));
    }
  }

  /// Hikari waits for a connection being opened for up to the login timeout when the pool is closed, which the state
  /// machine closing doesn't wait for while the database doesn't answer
  @Test
  public void closesThePoolWithoutWaitingForAConnectionBeingOpenedWhileTheDatabaseDoesNotAnswer() throws Exception {
    var paused = new Paused(Duration.ofSeconds(10));
    DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
    assertThat(wakeup.await(Duration.ofMillis(500))).isFalse();
    assertThat(paused.attempts.get()).isPositive();
    long start = System.nanoTime();
    ((AutoCloseable) wakeup.dataSource()).close();
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
    assertThat(wakeup.isAwake()).isFalse();
    assertThatThrownBy(() -> wakeup.dataSource().getConnection())
        .isInstanceOf(SQLException.class)
        .hasMessage("The connection pool is closed");
    HikariDataSource pool = wakeup.dataSource().unwrap(HikariDataSource.class);
    long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
    while (!pool.isClosed() && System.nanoTime() < deadline)
      Thread.sleep(100);
    assertThat(pool.isClosed()).isTrue();
  }

  /// The pool starts on the first attempt to connect, without a lock that closing it takes, so a pool closed while it
  /// starts, e.g. as building the state machine fails at once, must not be left running
  @Test
  public void leavesNoPoolRunningWhenClosedAsItStarts() throws Exception {
    var pauses = new ArrayList<Paused>();
    var wakeups = new ArrayList<DatabaseWakeup>();
    for (int i = 0; i < 5; i++) {
      var paused = new Paused();
      paused.startTime = Duration.ofMillis(500);
      pauses.add(paused);
      wakeups.add(paused.builder().buildWaking(Duration.ofSeconds(60), Clock.systemUTC()));
    }
    // Closed while the pools start
    Thread.sleep(Duration.ofMillis(200));
    for (DatabaseWakeup wakeup : wakeups)
      ((AutoCloseable) wakeup.dataSource()).close();
    long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
    for (DatabaseWakeup wakeup : wakeups) {
      HikariDataSource pool = wakeup.dataSource().unwrap(HikariDataSource.class);
      while (!pool.isClosed() && System.nanoTime() < deadline)
        Thread.sleep(50);
      assertThat(pool.isClosed()).isTrue();
    }
    Thread.sleep(Duration.ofSeconds(1));
    int attempts = pauses.stream().mapToInt(p -> p.attempts.get()).sum();
    pauses.forEach(p -> p.answers.set(true));
    Thread.sleep(Duration.ofSeconds(6));
    assertThat(pauses.stream().mapToInt(p -> p.attempts.get()).sum()).isEqualTo(attempts);
    assertThat(wakeups).noneMatch(DatabaseWakeup::isAwake);
  }

  /// The state machine closes the pool, which stops the wake-up as well
  @Test
  public void stopsConnectingWhenThePoolIsClosed() throws Exception {
    var paused = new Paused();
    DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
    assertThat(wakeup.await(Duration.ofMillis(500))).isFalse();
    ((AutoCloseable) wakeup.dataSource()).close();
    // The thread notices the pool is closed at its next attempt
    Thread.sleep(Duration.ofSeconds(3));
    int attempts = paused.attempts.get();
    paused.answers.set(true);
    Thread.sleep(Duration.ofSeconds(2));
    assertThat(paused.attempts.get()).isEqualTo(attempts);
    assertThat(wakeup.isAwake()).isFalse();
  }

  /// Sleeps the whole time, as a driver doesn't give up setting its login timeout when interrupted, and keeps the
  /// interrupt for what comes after, which Hikari would otherwise swallow as it logs a failed setLoginTimeout
  private static void sleepKeepingInterrupt(Duration duration) {
    long deadline = System.nanoTime() + duration.toNanos();
    boolean interrupted = false;
    for (long left = duration.toNanos(); left > 0; left = deadline - System.nanoTime()) {
      try {
        Thread.sleep(Duration.ofNanos(left));
      } catch (InterruptedException _) {
        interrupted = true;
      }
    }
    if (interrupted)
      Thread.currentThread().interrupt();
  }

  private static Database database(DataSource dataSource) {
    return new Database() {
      @Override
      public String name() {
        return "paused";
      }

      @Override
      public boolean isProduct(String productName) {
        return false;
      }

      @Override
      public DataSource dataSource(Config config) {
        return dataSource;
      }

      @Override
      public DatabaseClient client(DataSource dataSource) {
        throw new UnsupportedOperationException();
      }

      @Override
      public Mono<Integer> createSchema(DataSource schemaDataSource, String schemaName, String role) {
        throw new UnsupportedOperationException();
      }

      @Override
      public Mono<Void> grantRead(DataSource schemaDataSource, String schemaName, String role) {
        throw new UnsupportedOperationException();
      }
    };
  }

}
