package com.github.thxmasj.backend.chess;

import com.github.thxmasj.backend.core.JsonLinesListener;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.database.DataSourceBuilder;
import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.database.mssql.MssqlDatabase;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpInboxListener;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;

/// Analyses chess games: a game posted in PGN is analysed and annotated by Stockfish, and then summed up by a language
/// model, run locally or online, with what was good, what was bad and what to improve.
///
/// Usage:
///
/// - `chess-analysis` serves the application on `$PORT` until terminated.
/// - `chess-analysis engine` serves the engine service on `$PORT` until terminated, where Stockfish is installed.
/// - `chess-analysis migrate` creates the database schema and exits. Run it as a one-off admin process before serving.
public final class ChessAnalysis {

  private static final Database database = new MssqlDatabase();

  private ChessAnalysis() {}

  public static void main(String[] args) {
    long t0 = System.nanoTime();
    switch (args.length == 0 ? "serve" : args[0]) {
      case "serve" -> {
        Config config = Config.fromEnvironment(System.getenv());
        // The state machine runs the entity types of the same inbox the listener is given
        Games games = games(config);
        StateMachine stateMachine = stateMachine(config, games);
        DisposableServer server = serve(stateMachine, games, config.port());
        System.out.println("Listening on port " + server.port() + " after " + Duration.ofNanos(System.nanoTime() - t0).toMillis() + " ms");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
          server.disposeNow(Duration.ofSeconds(10));
          System.out.println("Stopped listening");
          try {
            stateMachine.close();
            System.out.println("Stopped state machine");
          } catch (Exception e) {
            System.err.println("Failed to stop state machine: " + e);
          }
        }));
        server.onDispose().block();
      }
      case "engine" -> {
        Config.Engine config = Config.Engine.fromEnvironment(System.getenv());
        DisposableServer server = new EngineService(config.settings()).listen(config.port());
        System.out.println("Engine service listening on port " + server.port() + " after " + Duration.ofNanos(System.nanoTime() - t0).toMillis() + " ms");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> server.disposeNow(Duration.ofSeconds(10))));
        server.onDispose().block();
      }
      case "migrate" -> {
        Config config = Config.fromEnvironment(System.getenv());
        migrate(config);
        System.out.println("Migrated schema " + config.schema());
      }
      default -> {
        System.err.println("Usage: chess-analysis [serve|engine|migrate]");
        System.exit(2);
      }
    }
  }

  /// Creates the schema if it does not exist, and fails if it exists with a different structure
  public static void migrate(Config config) {
    if (config.role() == null)
      throw new IllegalArgumentException("Environment variable DATABASE_ROLE is required for migration");
    database.createSchema(new DataSourceBuilder(database, config.database()).build(), config.schema(), config.role())
        .timeout(Duration.ofSeconds(30))
        .block();
  }

  static Games games(Config config) {
    if (config.engine() == null)
      throw new IllegalArgumentException("Environment variable ENGINE_URL is required");
    var model = config.model();
    return new Games(
        config.engine(),
        config.analysisTimeout(),
        new Forwarder(config.analysisTimeout(), Headers.of()),
        model,
        config.summaryTimeout(),
        model != null ? new Forwarder(config.summaryTimeout(), model.credentials()) : null
    );
  }

  static StateMachine stateMachine(Config config, Games games) {
    return new StateMachine(
        null,
        games.inbox().entityTypes(),
        new DataSourceBuilder(database, config.database()).buildPooled(),
        null, // The schema is created by the migrate admin process
        config.schema(),
        null,
        Clock.systemUTC(),
        new JsonLinesListener()
    );
  }

  static DisposableServer serve(StateMachine stateMachine, Games games, int port) {
    return new HttpInboxListener(stateMachine, games.inbox())
        .filter((request, next) -> request.method() == Method.GET && request.uri().getPath().equals("/health")
            ? Mono.just(new HttpResponse<>(200, "OK", Headers.of("Content-Type", "text/plain"), "OK".getBytes(StandardCharsets.UTF_8)))
            : next.apply(request))
        .listen(port);
  }

}
