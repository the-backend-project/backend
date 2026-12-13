package com.github.thxmasj.backend.core.test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

/// The test database, which CI starts in the background while Maven builds the modules.
///
/// CI sets `TEST_DATABASE_STATUS` to a file that the exit status of the script that starts the database is written to,
/// once the script ends. The tests that use the database wait for it with [#awaitStarted()] before they connect.
/// Without the variable, as when the database was started before the build, they don't wait.
public final class TestDatabase {

  private static final Duration timeout = Duration.ofMinutes(5);

  private TestDatabase() {}

  /// Waits until the script that starts the test database has ended, if CI runs it in the background
  ///
  /// @throws IllegalStateException if the script failed, or hasn't ended within 5 minutes
  public static synchronized void awaitStarted() {
    String status = System.getenv("TEST_DATABASE_STATUS");
    if (status == null || status.isBlank()) {
      return;
    }
    Path file = Path.of(status);
    Instant deadline = Instant.now().plus(timeout);
    try {
      while (!Files.exists(file)) {
        if (Instant.now().isAfter(deadline)) {
          throw new IllegalStateException("The test database hasn't started within " + timeout.toMinutes() + " minutes");
        }
        Thread.sleep(100);
      }
      String exitStatus = Files.readString(file).strip();
      if (!exitStatus.equals("0")) {
        throw new IllegalStateException("The test database didn't start: its script ended with exit status " + exitStatus);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for the test database to start", e);
    }
  }

}
