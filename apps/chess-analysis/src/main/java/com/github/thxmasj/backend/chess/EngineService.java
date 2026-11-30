package com.github.thxmasj.backend.chess;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.github.thxmasj.backend.core.DataType;
import io.netty.handler.codec.http.HttpResponseStatus;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.HttpServerResponse;

/// The engine service, `POST /analyses`, which analyses the game in PGN of the request with Stockfish and answers
/// with its [Analysis] as JSON. It is stateless, and runs where Stockfish is installed, as a backing service of the
/// application, which sends it the games by an outbox. A request is analysed the same way every time, so it can be
/// repeated.
///
/// | Response                  | When                                                                      |
/// |---------------------------|---------------------------------------------------------------------------|
/// | `200 OK`                  | The game is analysed                                                      |
/// | `422 Unprocessable Content` | The game is not one game in PGN, or has an illegal move, with the error |
/// | `503 Service Unavailable` | As many games as the service analyses at once are being analysed         |
/// | `500 Internal Server Error` | The engine failed, or took longer than the timeout                      |
final class EngineService {

  /// @param concurrency how many games are analysed at once, each by an engine process of its own
  /// @param timeout     the longest an analysis may take, after which its engine is stopped
  record Settings(Analyser.Settings analyser, int concurrency, Duration timeout) {}

  private final Settings settings;
  private final Analyser analyser;
  private final Semaphore slots;
  private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
    var thread = new Thread(r, "engine-watchdog");
    thread.setDaemon(true);
    return thread;
  });

  EngineService(Settings settings) {
    this.settings = settings;
    this.analyser = new Analyser(settings.analyser());
    this.slots = new Semaphore(settings.concurrency());
  }

  DisposableServer listen(int port) {
    return HttpServer.create()
        .port(port)
        .route(routes -> routes
            .post("/analyses", (request, response) -> request.receive().aggregate().asString(UTF_8)
                .defaultIfEmpty("")
                .flatMap(pgn -> analyse(pgn, response))
                .then())
            .get("/health", (_, response) -> response.header("Content-Type", "text/plain").sendString(Mono.just("OK")).then()))
        .bindNow();
  }

  private Mono<Void> analyse(String pgn, HttpServerResponse response) {
    Pgn.Game game;
    try {
      game = Pgn.read(pgn);
    } catch (IllegalArgumentException e) {
      return json(response, HttpResponseStatus.UNPROCESSABLE_ENTITY, Analysis.refused(e.getMessage()));
    }
    if (!slots.tryAcquire())
      return response.status(HttpResponseStatus.SERVICE_UNAVAILABLE).header("Retry-After", "10").send().then();
    return Mono.fromCallable(() -> analyse(game))
        .subscribeOn(Schedulers.boundedElastic())
        .doFinally(_ -> slots.release())
        .flatMap(analysis -> json(response, analysis.error() != null ? HttpResponseStatus.UNPROCESSABLE_ENTITY : HttpResponseStatus.OK, analysis))
        .onErrorResume(e -> {
          System.err.println("Analysis failed: " + e);
          return json(response, HttpResponseStatus.INTERNAL_SERVER_ERROR, Map.of("error", "The analysis failed"));
        });
  }

  /// Analyses the game with an engine process of its own, which is stopped when the timeout expires
  Analysis analyse(Pgn.Game game) {
    var a = settings.analyser();
    try (var engine = new Stockfish(a.path(), a.threads(), a.hash())) {
      var kill = watchdog.schedule(engine::kill, settings.timeout().toMillis(), TimeUnit.MILLISECONDS);
      try {
        return analyser.analyse(game, engine);
      } finally {
        kill.cancel(false);
      }
    }
  }

  private static Mono<Void> json(HttpServerResponse response, HttpResponseStatus status, Object body) {
    return response.status(status)
        .header("Content-Type", "application/json")
        .sendString(Mono.just(DataType.objectMapper.writeValueAsString(body)))
        .then();
  }

}
