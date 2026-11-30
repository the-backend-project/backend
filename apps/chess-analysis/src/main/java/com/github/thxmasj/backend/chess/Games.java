package com.github.thxmasj.backend.chess;

import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.core.Validated.invalid;
import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.Request;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.parseEntityId;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.github.thxmasj.backend.chess.Analysis.Move;
import com.github.thxmasj.backend.chess.Analysis.Side;
import com.github.thxmasj.backend.chess.LanguageModel.Summary;
import com.github.thxmasj.backend.core.BasicEventType;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Severity;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpClient;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest;
import com.github.thxmasj.backend.http.inbox.ResponseEventType;
import com.github.thxmasj.backend.http.outbox.AtLeastOnce;
import com.github.thxmasj.backend.http.outbox.AtLeastOnceDispatcher;
import com.github.thxmasj.backend.http.outbox.DispatchContext;
import com.github.thxmasj.backend.http.outbox.HttpOutboxRequest;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.core.JacksonException;

/// The games, an entity type with an entity for every game posted to `POST /games`. A game is analysed by the engine
/// service and then summed up by the language model, each by a request of an at-least-once outbox, which is stored
/// in the transaction of the transition sending it and sent again until it is answered. Analysing a game, and summing
/// it up, can be repeated, so a request sent twice does no harm.
///
/// ```
/// Begin --Game submitted--> Analysing --Game analysed--> Summarising --Game summarised--> Summarised
///                                     --Game analysed--> Analysed, without a language model
///                                     --Analysis refused--> Refused, e.g. for an illegal move
/// ```
///
/// `GET /games/{id}` and `GET /games/{id}/pgn` look the game up in any state, by an event which is not stored.
public final class Games {

  static final UUID Id = UUID.fromString("3b0f6c2e-8d41-4a7f-9e15-c6a2d8f4b071");

  enum States implements State {
    Analysing, Summarising, Analysed, Summarised, Refused
  }

  /// What a lookup of a game answers with
  ///
  /// @param status  the state of the game, e.g. `Summarised`
  /// @param error   why the game could not be analysed, if it was refused
  public record Report(
      UUID id,
      String status,
      Map<String, String> tags,
      String result,
      String engine,
      Integer depth,
      Side white,
      Side black,
      List<Move> moves,
      String annotatedPgn,
      String summary,
      String summaryModel,
      String error
  ) {}

  static final EventType<String, String> GameSubmitted = BasicEventType.of(
      "Game submitted",
      UUID.fromString("5c7e1a93-2f48-4d06-b8e1-7a3c9d2f5e14"),
      DataType.string()
  );
  /// The answer of the engine service, which the transition on it turns into one of the events below
  static final EventType<Analysis, Analysis> AnalysisReceived = BasicEventType.of(
      "Analysis received",
      UUID.fromString("e4a8b2d6-1c93-4f57-a0e8-3d6b9f1c7a25"),
      DataType.json(Analysis.class)
  );
  static final EventType<Analysis, Analysis> GameAnalysed = BasicEventType.of(
      "Game analysed",
      UUID.fromString("9d2f6a41-7e3b-4c85-b1a9-5f8e2c4d6b37"),
      DataType.json(Analysis.class)
  );
  static final EventType<String, String> AnalysisRefused = BasicEventType.of(
      "Analysis refused",
      UUID.fromString("1f6b3e8a-4d27-4a91-8c5e-b7d0a2f9e648"),
      DataType.string()
  );
  static final EventType<Summary, Summary> GameSummarised = BasicEventType.of(
      "Game summarised",
      UUID.fromString("7a3d9c15-6b82-4e40-9f2a-c8e1b5d3a759"),
      DataType.json(Summary.class)
  );
  static final EventType<Void, Void> GameLookedUp = BasicEventType.notStored(
      "Game looked up",
      UUID.fromString("c2e8f4a6-9b15-4d73-a6c0-1e9d7b3f5a86")
  );

  static final ResponseEventType<String> GameAccepted = new ResponseEventType<>(
      "Game accepted",
      UUID.fromString("4e9a1c7d-3f62-4b08-9d5e-a2c6f8b1d397"),
      DataType.string()
  );
  static final ResponseEventType<Report> GameReported = new ResponseEventType<>(
      "Game reported",
      UUID.fromString("8b5d2f9e-1a46-4c37-b0e9-6d4a3c8f2e18"),
      DataType.json(Report.class)
  );

  private final EntityType entityType;
  private final AtLeastOnceDispatcher<String, String> analyses;
  private final AtLeastOnceDispatcher<Analysis, String> summaries;
  private final HttpInbox inbox;

  /// @param engine          the base URI of the engine service
  /// @param analysisTimeout the longest an analysis may take, after which it is sent again
  /// @param engineClient    the HTTP client the games are sent to the engine service with
  /// @param model           the language model summing up the games, or null if they are not summed up
  /// @param modelClient     the HTTP client the summaries are requested with, with the credentials of the model
  Games(URI engine, Duration analysisTimeout, HttpClient engineClient, LanguageModel model, Duration summaryTimeout, HttpClient modelClient) {
    this.entityType = EntityType.of("Game", Id, () -> transitions(model != null));
    AtLeastOnce<String> analysis = HttpOutboxRequest.atLeastOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.json(Analysis.class))
        .forwarder(engineClient)
        .inflightTimeout(analysisTimeout)
        .processType(entityType)
        .contentParser(Games::analysis)
        .onSuccess(AnalysisReceived, HttpResponse::body)
        // A game the engine refuses is answered too, as the refusal is as final as an analysis
        .isAccepted(r -> r.statusCode() == 200 || r.statusCode() == 422)
        .isFailureTransient(r -> r.statusCode() >= 500)
        .isRejectedByInvalidResponse(d -> d.t1().statusCode() >= 400)
        .isFailureByInvalidResponseTransient(d -> LanguageModel.isTransient(d.t1().statusCode()))
        .isAttemptAvailable(retry -> retry.now().isBefore(retry.enqueueTime().plusDays(1)))
        .backoffAlgorithm(_ -> Duration.ofSeconds(30))
        .build("Analysis", UUID.fromString("6e1c8a3f-5d29-4b74-a8f0-2b9e7d4c1a63"));
    this.analyses = AtLeastOnceDispatcher.of(
        analysis,
        (String pgn) -> HttpRequest.create(Method.POST, resolve(engine, "analyses"), Headers.of("Content-Type", "application/x-chess-pgn"), pgn)
    );
    if (model != null) {
      AtLeastOnce<String> summary = HttpOutboxRequest.atLeastOnce()
          .requestPayloadType(DataType.string())
          .responsePayloadType(DataType.json(Summary.class))
          .forwarder(modelClient)
          .inflightTimeout(summaryTimeout)
          .processType(entityType)
          .contentParser(model::parse)
          .onSuccess(GameSummarised, HttpResponse::body)
          .isAccepted(r -> r.statusCode() == 200)
          .isFailureTransient(r -> LanguageModel.isTransient(r.statusCode()))
          .isRejectedByInvalidResponse(d -> d.t1().statusCode() >= 400)
          .isFailureByInvalidResponseTransient(d -> LanguageModel.isTransient(d.t1().statusCode()))
          .isAttemptAvailable(retry -> retry.now().isBefore(retry.enqueueTime().plusHours(6)))
          .backoffAlgorithm(retry -> Duration.ofSeconds(Math.min(600, 15L << (int) Math.min(5, retry.attemptNumber()))))
          .build("Summary", UUID.fromString("2d7f4b9a-8c31-4e65-b9d2-7a1e5c3f8b40"));
      this.summaries = AtLeastOnceDispatcher.of(summary, model::request);
    } else {
      this.summaries = null;
    }
    this.inbox = HttpInbox.of(List.of(submission(), lookup(), pgnLookup()));
  }

  /// The games of the entity types only, with a language model, e.g. for a diagram or a backoffice, whose requests are
  /// not sent
  public static Games model() {
    var model = new LanguageModel(LanguageModel.OpenAi, URI.create("http://localhost"), "model", null, "English", 1);
    return new Games(URI.create("http://localhost"), Duration.ofMinutes(10), null, model, Duration.ofMinutes(5), null);
  }

  public EntityType entityType() {
    return entityType;
  }

  /// The inbox of the application, whose entity types are those to create the state machine with
  public HttpInbox inbox() {
    return inbox;
  }

  private static URI resolve(URI base, String path) {
    String s = base.toString();
    return URI.create(s.endsWith("/") ? s + path : s + "/" + path);
  }

  /// The analysis of a response of the engine service, an analysis or a refusal
  private static Validated<Analysis> analysis(HttpResponse<byte[]> response) {
    if (response.statusCode() != 200 && response.statusCode() != 422)
      return invalid("Status " + response.statusCode());
    if (response.body() == null)
      return invalid("No body");
    try {
      Analysis analysis = DataType.objectMapper.readValue(new String(response.body(), UTF_8), Analysis.class);
      if (response.statusCode() == 422 && analysis.error() == null)
        return invalid("A refusal without an error");
      if (response.statusCode() == 200 && analysis.annotatedPgn() == null)
        return invalid("An analysis without the annotated game");
      return valid(analysis);
    } catch (JacksonException e) {
      return invalid("Not an analysis: " + e.getOriginalMessage());
    }
  }

  /// A game posted, `POST /games`, with one game in PGN, answered with `202 Accepted` and where to look it up
  private HttpInboxRequest<String> submission() {
    return HttpInboxRequest
        .matching(m -> m.method() == Method.POST && m.uri().getPath().equals("/games"))
        .contentParser(Games::pgn)
        .process(GameSubmitted, entityType, r -> r.body(), newEntity())
        .response(GameAccepted, c -> json(
            202,
            "Accepted",
            Headers.of("Location", "/games/" + c.input(), "X-Correlation-Id", c.correlationId()),
            Map.of("id", c.input(), "status", States.Analysing.name())
        ))
        .build("GameSubmission", UUID.fromString("a5c3e7b1-9d24-4f68-8e0a-4b2d6f9c1e73"));
  }

  /// The PGN of a request, if it is one game whose syntax is valid. Whether its moves are legal is told by the engine.
  private static Validated<String> pgn(HttpRequest<byte[]> request) {
    if (request.body() == null)
      return invalid("No game");
    String pgn = new String(request.body(), UTF_8);
    try {
      Pgn.read(pgn);
      return valid(pgn);
    } catch (IllegalArgumentException e) {
      return invalid(e.getMessage());
    }
  }

  /// A lookup of a game, `GET /games/{id}`, answered with its [Report] as JSON
  private HttpInboxRequest<Void> lookup() {
    return HttpInboxRequest
        .matching(m -> m.method() == Method.GET && m.uri().getPath().matches("/games/[^/]+"))
        .noContent()
        .notStored()
        .process(GameLookedUp, entityType, parseEntityId("GET /games/([^/?]+)(\\?.*)?", 1))
        .response(GameReported, c -> json(200, "OK", Headers.of("X-Correlation-Id", c.correlationId()), c.input()))
        .build("GameLookup", UUID.fromString("f1b9d3a7-2c58-4e06-b4f8-9a7c1e5d3b29"));
  }

  /// A lookup of the annotated game, `GET /games/{id}/pgn`, answered with it in PGN, or `409 Conflict` if it is not
  /// analysed
  private HttpInboxRequest<Void> pgnLookup() {
    return HttpInboxRequest
        .matching(m -> m.method() == Method.GET && m.uri().getPath().matches("/games/[^/]+/pgn"))
        .noContent()
        .notStored()
        .process(GameLookedUp, entityType, parseEntityId("GET /games/([^/?]+)/pgn(\\?.*)?", 1))
        .response(GameReported, c -> c.input().annotatedPgn() != null
            ? new HttpResponse<>(
                200,
                "OK",
                Headers.of("Content-Type", "application/x-chess-pgn;charset=UTF-8", "X-Correlation-Id", c.correlationId()),
                c.input().annotatedPgn().getBytes(UTF_8)
            )
            : json(409, "Conflict", Headers.of("X-Correlation-Id", c.correlationId()), Map.of(
                "status", c.input().status(),
                "error", c.input().error() != null ? c.input().error() : "The game is not analysed yet"
            )))
        .build("AnnotatedGameLookup", UUID.fromString("0c4e8a2f-6b19-4d75-9e3a-d1f7b5c9a284"));
  }

  private static HttpResponse<byte[]> json(int status, String reason, Headers headers, Object body) {
    return new HttpResponse<>(
        status,
        reason,
        headers.with("Content-Type", "application/json;charset=UTF-8"),
        DataType.objectMapper.writeValueAsString(body).getBytes(UTF_8)
    );
  }

  private Map<State, List<TransitionModel<?, ?>>> transitions(boolean summed) {
    var transitions = new LinkedHashMap<State, List<TransitionModel<?, ?>>>();
    transitions.put(Begin, List.of(
        onEvent(GameSubmitted).to(States.Analysing)
            .assemble(c -> tuple(c.input(), DispatchContext.of(c), c.log().entityId().toString()))
            .trigger(analyses.requestDispatched()).withReactive(d -> analyses.input(d.t2(), d.t1())).on(analyses.outbox()).identifiedBy(newEntityId())
            .trigger(GameAccepted).with(d -> d.t1().t3()).on(Request).identifiedBy(entityIdFromSession())
            .output(d -> d.t1().t1().t1())
    ));
    transitions.put(States.Analysing, List.of(
        onEvent(AnalysisReceived).to(States.Analysing)
            .assembleInput()
            .when(a -> a.error() != null).then(
                onEvent(AnalysisRefused).to(States.Refused).severity(Severity.Warning).assembleInput().output(e -> e),
                Analysis::error
            )
            .otherwise(analysed(summed), a -> a),
        lookedUp(States.Analysing)
    ));
    if (summed) {
      transitions.put(States.Summarising, List.of(
          onEvent(GameSummarised).to(States.Summarised).assembleInput().output(s -> s),
          lookedUp(States.Summarising)
      ));
      transitions.put(States.Summarised, List.of(lookedUp(States.Summarised)));
    } else {
      transitions.put(States.Analysed, List.of(lookedUp(States.Analysed)));
    }
    transitions.put(States.Refused, List.of(lookedUp(States.Refused)));
    return transitions;
  }

  /// The game analysed, which is summed up by the language model, if there is one
  private TransitionModel<Analysis, Analysis> analysed(boolean summed) {
    if (!summed)
      return onEvent(GameAnalysed).to(States.Analysed).assembleInput().output(a -> a);
    return onEvent(GameAnalysed).to(States.Summarising)
        .assemble(c -> tuple(c.input(), DispatchContext.of(c)))
        .trigger(summaries.requestDispatched()).withReactive(d -> summaries.input(d.t2(), d.t1())).on(summaries.outbox()).identifiedBy(newEntityId())
        .output(d -> d.t1().t1());
  }

  private static TransitionModel<Void, Void> lookedUp(States state) {
    return onEvent(GameLookedUp).to(state)
        .assemble(c -> report(c.log(), state))
        .trigger(GameReported).with(r -> r).on(Request).identifiedBy(entityIdFromSession())
        .output();
  }

  private static Report report(EventLog log, States state) {
    Analysis analysis = log.lastIfExists(GameAnalysed).orElse(null);
    Summary summary = log.lastIfExists(GameSummarised).orElse(null);
    String error = log.lastIfExists(AnalysisRefused).orElse(null);
    if (analysis == null) {
      var tags = new LinkedHashMap<String, String>();
      try {
        tags.putAll(Pgn.read(log.one(GameSubmitted)).tags());
      } catch (IllegalArgumentException _) {
        // Submitted games are valid
      }
      return new Report(log.entityId(), state.name(), tags, null, null, null, null, null, new ArrayList<>(), null, null, null, error);
    }
    return new Report(
        log.entityId(),
        state.name(),
        analysis.tags(),
        analysis.result(),
        analysis.engine(),
        analysis.depth(),
        analysis.white(),
        analysis.black(),
        analysis.moves(),
        analysis.annotatedPgn(),
        summary != null ? summary.text() : null,
        summary != null ? summary.model() : null,
        null
    );
  }

}
