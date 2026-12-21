package com.github.thxmasj.backend.database.mssql;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;

public class MssqlDatabaseTest {

  private final MssqlDatabase database = new MssqlDatabase();

  @Test
  public void whenAzureSqlResumesThenUnavailable() {
    assertTrue(database.isUnavailable(new SQLException("Database 'app' on server 'x' is not currently available.", "S0001", 40613)));
    assertTrue(database.isUnavailable(new RuntimeException(new SQLException("The service is currently busy.", "S0001", 40501))));
  }

  @Test
  public void whenConnectionFailsThenUnavailable() {
    assertTrue(database.isUnavailable(new SQLException("The TCP/IP connection to the host has failed.", "08S01", 0)));
  }

  @Test
  public void whenOtherErrorThenNotUnavailable() {
    // A wrong database name gives 4060 too, which trying again doesn't help
    assertFalse(database.isUnavailable(new SQLException("Cannot open database \"app\" requested by the login.", "S0001", 4060)));
    assertFalse(database.isUnavailable(new SQLException("Login failed for user 'admin'.", "S0001", 18456)));
  }

}
