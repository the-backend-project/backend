package com.github.thxmasj.backend.chess;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.chess.Analysis.Classification;
import com.github.thxmasj.backend.chess.Analysis.Move;
import com.github.thxmasj.backend.chess.Analysis.Side;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.StateMachine;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import reactor.netty.DisposableServer;
import tools.jackson.databind.JsonNode;

/// Runs the application against the test database, the way it is deployed: migrate as admin, then serve as an ordinary
/// login, with stubs of the engine service and of a language model with the Chat Completions API, as run locally
public class ChessAnalysisTest {

  private static final String schema = UUID.randomUUID().toString();
  private static final String game = """
      [White "Scholar"]
      [Black "Victim"]

      1. e4 e5 2. Bc4 Nc6 3. Qh5 Nf6 4. Qxf7# 1-0
      """;
  private static final List<String> modelRequests = new CopyOnWriteArrayList<>();
  private static final List<String> modelAuthorizations = new CopyOnWriteArrayList<>();
  private static HttpServer stubs;
  private static StateMachine stateMachine;
  private static DisposableServer server;

  @BeforeAll
  public static void setUp() throws IOException {
    stubs = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    stubs.createContext("/engine/analyses", ChessAnalysisTest::engine);
    stubs.createContext("/model/chat/completions", ChessAnalysisTest::model);
    stubs.start();
    ChessAnalysis.migrate(config("sa", "A_Str0ng_Required_Password"));
    Config config = config("testlogin", "Please_hide_me!");
    Games games = ChessAnalysis.games(config);
    stateMachine = ChessAnalysis.stateMachine(config, games);
    server = ChessAnalysis.serve(stateMachine, games, config.port());
  }

  @AfterAll
  public static void tearDown() throws Exception {
    if (server != null)
      server.disposeNow();
    if (stateMachine != null)
      stateMachine.close();
    stubs.stop(0);
  }

  private static Config config(String user, String password) {
    var env = new HashMap<String, String>();
    env.putAll(Map.of(
        "PORT", "0",
        "DATABASE_HOST", "localhost",
        "DATABASE_PORT", "11433",
        "DATABASE_NAME", "work",
        "DATABASE_USER", user,
        "DATABASE_PASSWORD", password,
        "DATABASE_TRUST_SERVER_CERTIFICATE", "true",
        "DATABASE_SCHEMA", schema,
        "DATABASE_ROLE", "Test"
    ));
    String stubUri = "http://localhost:" + stubs.getAddress().getPort();
    env.putAll(Map.of(
        "ENGINE_URL", stubUri + "/engine",
        "LLM_API", "openai",
        "LLM_URL", stubUri + "/model",
        "LLM_MODEL", "local-model",
        "LLM_API_KEY", "local-key",
        "SUMMARY_LANGUAGE", "Norwegian"
    ));
    return Config.fromEnvironment(env);
  }

  /// The engine service, which refuses a game with the illegal move Ke3, and analyses any other as the scholar's mate
  private static void engine(HttpExchange exchange) throws IOException {
    String pgn = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
    Analysis analysis = pgn.contains("Ke3") ? Analysis.refused("Illegal move Ke3") : new Analysis(
        "Stockfish 19",
        18,
        Pgn.read(pgn).tags(),
        "1-0",
        List.of(
            new Move(5, 3, true, "Qh5", "Nf3", "-0.33", 60, 3.1, Classification.Good),
            new Move(6, 3, false, "Nf6", "g6", "#1", 1300, 50, Classification.Blunder)
        ),
        new Side(90, 30, 0, 0, 0),
        new Side(40, 200, 0, 0, 1),
        "[White \"Scholar\"]\n\n3. Qh5 Nf6?? 4. Qxf7# 1-0\n",
        null
    );
    respond(exchange, analysis.error() != null ? 422 : 200, DataType.objectMapper.writeValueAsString(analysis));
  }

  /// A local language model, which reasons before it answers
  private static void model(HttpExchange exchange) throws IOException {
    modelRequests.add(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
    modelAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
    respond(exchange, 200, """
        {"model": "local-model", "choices": [{"message": {"role": "assistant",
        "content": "<think>Hmm.</think>\\n**Oversikt**: Svart overså matt."}, "finish_reason": "stop"}]}
        """);
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  @Test
  public void whenAGameIsPostedThenItIsAnalysedAndSummedUp() throws Exception {
    HttpResponse<String> response = post("/games", game);
    assertThat(response.statusCode()).isEqualTo(202);
    String location = response.headers().firstValue("Location").orElseThrow();
    JsonNode accepted = DataType.objectMapper.readTree(response.body());
    assertThat(location).isEqualTo("/games/" + accepted.path("id").asString());
    assertThat(accepted.path("status").asString()).isEqualTo("Analysing");

    JsonNode report = await(location, "Summarised");
    assertThat(report.path("engine").asString()).isEqualTo("Stockfish 19");
    assertThat(report.path("tags").path("White").asString()).isEqualTo("Scholar");
    assertThat(report.path("black").path("blunders").asInt()).isEqualTo(1);
    assertThat(report.path("moves").path(1).path("classification").asString()).isEqualTo("Blunder");
    assertThat(report.path("summary").asString()).isEqualTo("**Oversikt**: Svart overså matt.");
    assertThat(report.path("summaryModel").asString()).isEqualTo("local-model");

    // The model is asked in the language configured, with the analysis, and its key is added by the client
    String request = modelRequests.stream().filter(r -> r.contains("Scholar")).findFirst().orElseThrow();
    assertThat(request).contains("\"model\":\"local-model\"").contains("in Norwegian").contains("3... Nf6: blunder, g6 was best");
    assertThat(modelAuthorizations).contains("Bearer local-key");

    HttpResponse<String> pgn = get(location + "/pgn");
    assertThat(pgn.statusCode()).isEqualTo(200);
    assertThat(pgn.headers().firstValue("Content-Type")).hasValue("application/x-chess-pgn;charset=UTF-8");
    assertThat(pgn.body()).contains("Nf6??");
  }

  @Test
  public void whenAGameHasAnIllegalMoveThenItIsRefused() throws Exception {
    HttpResponse<String> response = post("/games", "1. e4 e5 2. Ke3 *");
    assertThat(response.statusCode()).isEqualTo(202);
    String location = response.headers().firstValue("Location").orElseThrow();
    JsonNode report = await(location, "Refused");
    assertThat(report.path("error").asString()).isEqualTo("Illegal move Ke3");
    HttpResponse<String> pgn = get(location + "/pgn");
    assertThat(pgn.statusCode()).isEqualTo(409);
    assertThat(pgn.body()).contains("Illegal move Ke3");
  }

  @Test
  public void whenTheTextIsNotAGameThenBadRequest() throws Exception {
    assertThat(post("/games", "Hello, world!").statusCode()).isEqualTo(400);
    assertThat(post("/games", "").statusCode()).isEqualTo(400);
  }

  @Test
  public void whenAnUnknownGameIsLookedUpThenItIsNotFound() throws Exception {
    assertThat(get("/games/" + UUID.randomUUID()).statusCode()).isBetween(400, 499);
    assertThat(get("/games/not-an-id").statusCode()).isEqualTo(400);
  }

  @Test
  public void whenGetHealthThenOk() throws Exception {
    assertThat(get("/health").statusCode()).isEqualTo(200);
  }

  /// The report of the game, once it is in the state, which the outboxes get it to after a while
  private static JsonNode await(String location, String status) throws Exception {
    long deadline = System.currentTimeMillis() + 30_000;
    JsonNode report;
    do {
      HttpResponse<String> response = get(location);
      assertThat(response.statusCode()).isEqualTo(200);
      report = DataType.objectMapper.readTree(response.body());
      if (report.path("status").asString().equals(status))
        return report;
      Thread.sleep(100);
    } while (System.currentTimeMillis() < deadline);
    throw new AssertionError("The game is " + report.path("status").asString() + ", not " + status);
  }

  private static HttpResponse<String> get(String path) throws IOException, InterruptedException {
    return send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + path)).build());
  }

  private static HttpResponse<String> post(String path, String body) throws IOException, InterruptedException {
    return send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + path))
        .header("Content-Type", "application/x-chess-pgn")
        .POST(BodyPublishers.ofString(body))
        .build());
  }

  private static HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
    try (var client = HttpClient.newHttpClient()) {
      return client.send(request, BodyHandlers.ofString());
    }
  }

}
