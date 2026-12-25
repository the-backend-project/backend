package com.github.thxmasj.backend.core.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.thxmasj.backend.core.database.DatabaseClient.Config;
import com.github.thxmasj.backend.core.database.DatabaseClient.Config.Authentication;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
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

    Paused() throws SQLException {
      when(dataSource.getConnection()).thenAnswer(_ -> {
        attempts.incrementAndGet();
        if (!answers.get())
          throw new SQLException("The database is resuming");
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
  public void buildsThePoolWithoutWaitingAndTellsWhenTheDatabaseHasAnswered() throws SQLException {
    var paused = new Paused();
    var clock = new TestClock();
    try (DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), clock)) {
      var pool = (HikariDataSource) wakeup.dataSource();
      try {
        assertThat(wakeup.isAwake()).isFalse();
        assertThat(wakeup.await(Duration.ofMillis(1500))).isFalse();
        assertThat(paused.attempts.get()).isPositive();
        assertThat(pool.getConnectionTimeout()).isEqualTo(DatabaseWakeup.WAKING_CONNECTION_TIMEOUT.toMillis());

        assertThat(wakeup.remaining()).isEqualTo(Duration.ofSeconds(60));
        clock.advance(Duration.ofSeconds(45));
        assertThat(wakeup.remaining()).isEqualTo(Duration.ofSeconds(15));
        clock.advance(Duration.ofSeconds(20));
        assertThat(wakeup.remaining()).isEqualTo(Duration.ZERO);

        paused.answers.set(true);
        assertThat(wakeup.await(Duration.ofSeconds(10))).isTrue();
        assertThat(wakeup.isAwake()).isTrue();
        assertThat(wakeup.remaining()).isEqualTo(Duration.ZERO);
        assertThat(pool.getConnectionTimeout()).isEqualTo(DatabaseWakeup.AWAKE_CONNECTION_TIMEOUT.toMillis());
      } finally {
        pool.close();
      }
    }
  }

  @Test
  public void answersAtOnceWhenTheDatabaseIsUp() throws SQLException {
    var paused = new Paused();
    paused.answers.set(true);
    try (DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), Clock.systemUTC())) {
      try {
        assertThat(wakeup.await(Duration.ofSeconds(10))).isTrue();
      } finally {
        ((HikariDataSource) wakeup.dataSource()).close();
      }
    }
  }

  /// The state machine closes the pool, which stops the wake-up as well
  @Test
  public void stopsConnectingWhenThePoolIsClosed() throws Exception {
    var paused = new Paused();
    DatabaseWakeup wakeup = paused.builder().buildWaking(Duration.ofSeconds(60), Clock.systemUTC());
    assertThat(wakeup.await(Duration.ofMillis(500))).isFalse();
    ((HikariDataSource) wakeup.dataSource()).close();
    // The thread notices the pool is closed within the connection timeout and retry interval
    Thread.sleep(DatabaseWakeup.WAKING_CONNECTION_TIMEOUT.plusSeconds(2));
    int attempts = paused.attempts.get();
    paused.answers.set(true);
    Thread.sleep(Duration.ofSeconds(2));
    assertThat(paused.attempts.get()).isEqualTo(attempts);
    assertThat(wakeup.isAwake()).isFalse();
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
