package com.github.thxmasj.backend.database.pgsql;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/// Needs no database, but is tagged as the module's tests are, which run with `-Ddatabase=pgsql-jdbc` and only those
/// tagged `database`
@Tag("database")
public class PgsqlDatabaseTest {

  private final PgsqlDatabase database = new PgsqlDatabase();

  @Test
  public void whenStartingUpOrRefusedThenUnavailable() {
    assertTrue(database.isUnavailable(new SQLException("FATAL: the database system is starting up", "57P03")));
    assertTrue(database.isUnavailable(new RuntimeException(new SQLException("Connection refused", "08001"))));
  }

  @Test
  public void whenOtherErrorThenNotUnavailable() {
    assertFalse(database.isUnavailable(new SQLException("password authentication failed", "28P01")));
    assertFalse(database.isUnavailable(new SQLException("database \"app\" does not exist", "3D000")));
  }

}
