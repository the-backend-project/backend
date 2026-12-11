package com.github.thxmasj.backend.helloworld.api;

import com.github.thxmasj.backend.core.JsonLinesListener;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.database.DataSourceBuilder;
import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.database.mssql.MssqlDatabase;
import com.github.thxmasj.backend.http.inbox.HttpServer;
import com.github.thxmasj.backend.http.inbox.NettyHttpServer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import reactor.core.publisher.Mono;

/// A hello world web application built with the HTTP inbox and the state machine, following the principles of
/// [the twelve-factor app](https://12factor.net/).
///
/// Usage:
///
/// - `hello-world-api` serves HTTP on `$PORT` until terminated.
/// - `hello-world-api migrate` creates the database schema and exits. Run it as a one-off admin process before serving.
public final class HelloWorld {

  // The application is configured and deployed for SQL Server, including Azure SQL
  private static final Database database = new MssqlDatabase();

  private HelloWorld() {}

  public static void main(String[] args) {
    long t0 = System.nanoTime();
    Config config = Config.fromEnvironment(System.getenv());
    switch (args.length == 0 ? "serve" : args[0]) {
      case "serve" -> {
        StateMachine stateMachine = stateMachine(config);
        HttpServer.Listening server = serve(stateMachine, config.port());
        System.out.println("Listening on port " + server.port() + " after " + Duration.ofNanos(System.nanoTime() - t0).toMillis() + " ms");
        // A container runtime stops the process with SIGTERM, which runs the shutdown hooks
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
          try {
            server.close();
            System.out.println("Stopped listening");
          } catch (RuntimeException e) {
            System.err.println("Failed to stop listening: " + e);
          }
          try {
            stateMachine.close();
            System.out.println("Stopped state machine");
          } catch (Exception e) {
            System.err.println("Failed to stop state machine: " + e);
          }
        }));
        server.awaitClosed();
      }
      case "migrate" -> {
        migrate(config);
        System.out.println("Migrated schema " + config.schema());
      }
      default -> {
        System.err.println("Usage: hello-world-api [serve|migrate]");
        System.exit(2);
      }
    }
  }

  /// Creates the schema if it does not exist, and fails if it exists with a different structure.
  public static void migrate(Config config) {
    if (config.role() == null)
      throw new IllegalArgumentException("Environment variable DATABASE_ROLE is required for migration");
    database.createSchema(new DataSourceBuilder(database, config.database()).build(), config.schema(), config.role())
        .timeout(Duration.ofSeconds(30))
        .block();
  }

  public static StateMachine stateMachine(Config config) {
    return new StateMachine(
        null,
        Api.Inbox.entityTypes(),
        new DataSourceBuilder(database, config.database()).buildPooled(),
        null, // The schema is created by the migrate admin process
        config.schema(),
        null,
        Clock.systemUTC(),
        // Writes the events to stdout, one line per event, and leaves routing and storage of the stream to the
        // execution environment (12-factor XI)
        new JsonLinesListener()
    );
  }

  public static HttpServer.Listening serve(StateMachine stateMachine, int port) {
    return new NettyHttpServer(stateMachine, Api.Inbox)
        .filter((request, next) -> isHealthCheck(request.method(), request.uri().getPath())
            ? Mono.just(new HttpResponse<>(200, "OK", Headers.of("Content-Type", "text/plain"), "OK".getBytes(StandardCharsets.UTF_8)))
            : next.apply(request))
        .listen(port);
  }

  private static boolean isHealthCheck(Method method, String path) {
    return method == Method.GET && path.equals("/health");
  }

}
