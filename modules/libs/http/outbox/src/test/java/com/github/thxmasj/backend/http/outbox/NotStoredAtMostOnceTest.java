package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.EventTrigger.trigger;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Validated.invalid;
import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.HttpRequest.Method.GET;
import static com.github.thxmasj.backend.http.HttpRequest.Method.POST;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.JsonLinesListener;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.test.Init;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.Masking;
import com.github.thxmasj.backend.transport.outbox.AtMostOnce;
import com.github.thxmasj.backend.transport.outbox.AtMostOnceBuilder;
import com.github.thxmasj.backend.transport.outbox.AtMostOnceDispatcher;
import com.github.thxmasj.backend.transport.outbox.BatchedAtMostOnceDispatcher;
import com.github.thxmasj.backend.transport.outbox.OutboxRequest.BatchedRequest;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import reactor.core.publisher.Mono;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/// An `AtMostOnce` request which isn't stored: an entity of the session only, whose outcomes reach the process by its
/// callbacks in the session, while nothing of the request is in the event log
public class NotStoredAtMostOnceTest {

  enum States implements State {Waiting, Done}

  static final EventType<String, Void> Started = EventType.of("Started", UUID.randomUUID(), DataType.string(), DataType.none());
  static final EventType<String, String> Accepted = EventType.of("Accepted", UUID.randomUUID(), DataType.string());
  static final EventType<String, String> Rejected = EventType.of("Rejected", UUID.randomUUID(), DataType.string());
  static final EventType<Void, Void> NotSent = EventType.of("Not sent", UUID.randomUUID());
  static final EventType<Void, Void> NoResponse = EventType.of("No response", UUID.randomUUID());
  static final EventType<String, String> InvalidRejected = EventType.of("Invalid, rejected", UUID.randomUUID(), DataType.string());
  static final EventType<String, String> InvalidUnknown = EventType.of("Invalid, unknown", UUID.randomUUID(), DataType.string());

  static HttpServer server;

  @BeforeAll
  public static void setup() throws IOException {
    // A thread for each request, as one the server delays mustn't hold up those of the other tests
    server = HttpServer.create(new InetSocketAddress(0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
  }

  /// A stored process, which dispatches a request which isn't stored, and is told its outcome by the callbacks
  private record Fixture(StateMachine machine, String schema, EntityType process, AtMostOnce.NotStored<HttpRequest<String>> exchange, List<String> lines) {

    static Fixture create() {
      return create(DataType.string(), NotStoredAtMostOnceTest::request);
    }

    /// @param request the request message made of the URI the process is started with
    static Fixture create(DataType<String> requestPayloadType, Function<String, HttpRequest<String>> request) {
      var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
      EntityType process = EntityType.of("Process", UUID.randomUUID(), processTransitions::get);
      AtMostOnce.NotStored<HttpRequest<String>> exchange = builder(process, requestPayloadType).notStored().build("Fetch", UUID.randomUUID());
      processTransitions.set(Map.of(
          Begin, List.of(
              onEvent(Started).to(States.Waiting)
                  .assembleInput()
                  .trigger(exchange.requestDispatched()).with(request)
                  .on(exchange).identifiedBy(newEntityId())
                  .output()
          ),
          States.Waiting, List.of(
              onEvent(Accepted).to(States.Done).assembleInput().output(d -> d),
              onEvent(Rejected).to(States.Done).assembleInput().output(d -> d),
              onEvent(NotSent).to(States.Done).output(),
              onEvent(NoResponse).to(States.Done).output(),
              onEvent(InvalidRejected).to(States.Done).assembleInput().output(d -> d),
              onEvent(InvalidUnknown).to(States.Done).assembleInput().output(d -> d)
          ),
          States.Done, List.of()
      ));
      String schema = UUID.randomUUID().toString();
      List<String> lines = new CopyOnWriteArrayList<>();
      var machine = Init.stateMachine(schema, List.of(process, exchange), Clock.systemUTC(), new JsonLinesListener(lines::add, Clock.systemUTC()));
      return new Fixture(machine, schema, process, exchange, lines);
    }

    /// Dispatches the request to the URI, and gives the callback's event on the process, from the session
    Event<?> dispatch(String uri) {
      return machine.onEvent(trigger(Started, process), uri)
          .filter(event -> List.of(Accepted, Rejected, NotSent, NoResponse, InvalidRejected, InvalidUnknown).contains(event.type()))
          .blockFirst(Duration.ofSeconds(10));
    }

    /// Nothing of the outbox request is stored: no entity but the process, no index, no delayed trigger
    void assertNothingOfTheRequestIsStored(UUID processId) {
      assertThat(column("SELECT EntityTypeId FROM \"" + schema + "\".\"Entity\"", "EntityTypeId")).containsOnly(process.id());
      assertThat(column("SELECT EntityId FROM \"" + schema + "\".\"Event\"", "EntityId")).containsOnly(processId);
      assertThat(column("SELECT EntityId FROM \"" + schema + "\".\"IndexEvent\"", "EntityId")).isEmpty();
      assertThat(column("SELECT EntityId FROM \"" + schema + "\".\"DelayedTrigger\"", "EntityId")).isEmpty();
      assertThat(lines).anyMatch(l -> l.contains("\"eventType\":\"Request dispatched\"") && l.contains("\"stored\":false"));
    }

    /// The callback is stored on the process, which is stored
    void assertStoredOnTheProcess(UUID processId, EventType<?, ?> callback) {
      assertThat(Init.client().sql("SELECT Type FROM \"" + schema + "\".\"Event\" WHERE EntityId=:id")
          .name("Test.Types")
          .bind("id", processId)
          .map(row -> row.get("Type", UUID.class))
          .all()
          .collectList()
          .block()).contains(Started.id(), callback.id());
    }

    private List<UUID> column(String sql, String column) {
      return Init.client().sql(sql).name("Test.Column").map(row -> row.get(column, UUID.class)).all().collectList().block();
    }
  }

  /// A request with the body `hello`, which the content parser sees as it was sent, as nothing masks it
  private static HttpRequest<String> request(String uri) {
    return HttpRequest.create(POST, URI.create(uri), "hello");
  }

  private static String uri(String path) {
    return "http://localhost:" + server.getAddress().getPort() + path;
  }

  /// Answers the path with the status and the body
  private static String respond(int status, String body) {
    String path = "/" + UUID.randomUUID();
    server.createContext(path, exchange -> {
      exchange.getRequestBody().readAllBytes();
      byte[] bytes = body.getBytes();
      exchange.sendResponseHeaders(status, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    return uri(path);
  }

  private static HttpAtMostOnceBuilder.RollbackOnAcceptedOutboxStep<String> builder(EntityType process) {
    return builder(process, DataType.string());
  }

  private static HttpAtMostOnceBuilder.RollbackOnAcceptedOutboxStep<String> builder(EntityType process, DataType<String> requestPayloadType) {
    return HttpOutbox.atMostOnce()
        .requestPayloadType(requestPayloadType)
        .responsePayloadType(DataType.string())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .inflightTimeout(Duration.ofMillis(500))
        .processType(process)
        .onNotSent(NotSent)
        .onMissingResponse(NoResponse)
        .onInvalidResponseRejection(InvalidRejected, r -> r.t2())
        .onInvalidResponseUnknown(InvalidUnknown, r -> r.t2())
        // Parses the response in the session, with the request as it was sent
        .contentParser((request, response) -> {
          String body = new String(response.body());
          return body.equals("garbage") ? invalid("garbage") : valid(request.body() + " " + body);
        })
        .onSuccess(Accepted, HttpResponse::body)
        .onFailure(Rejected, HttpResponse::body)
        .isAccepted(r -> r.statusCode() == 200)
        .isRejected(r -> r.statusCode() == 400)
        .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400);
  }

  @Test
  public void anAcceptedRequestIsToldTheProcessInTheSessionAndNotStored() {
    var fixture = Fixture.create();
    Event<?> callback = fixture.dispatch(respond(200, "world"));
    assertEquals(Accepted, callback.type());
    assertEquals("hello world", callback.getUnmarshalledData());
    fixture.assertNothingOfTheRequestIsStored(callback.entityId());
    fixture.assertStoredOnTheProcess(callback.entityId(), Accepted);
  }

  @Test
  public void aRejectedRequestIsToldTheProcessInTheSessionAndNotStored() {
    var fixture = Fixture.create();
    Event<?> callback = fixture.dispatch(respond(400, "no"));
    assertEquals(Rejected, callback.type());
    assertEquals("hello no", callback.getUnmarshalledData());
    fixture.assertNothingOfTheRequestIsStored(callback.entityId());
  }

  /// Without a delayed `TimeoutExpired`, the send times out itself at the inflight timeout, in the session
  @Test
  public void aRequestWithoutAResponseBeforeTheInflightTimeoutIsUnknownInTheSession() {
    var fixture = Fixture.create();
    String path = "/" + UUID.randomUUID();
    Init.addDelayContext(server, path, Duration.ofSeconds(3));
    long start = System.nanoTime();
    Event<?> callback = fixture.dispatch(uri(path));
    assertEquals(NoResponse, callback.type());
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
    fixture.assertNothingOfTheRequestIsStored(callback.entityId());
  }

  @Test
  public void aRequestWhoseConnectionFailedIsNotSentInTheSession() throws IOException {
    var fixture = Fixture.create();
    int port;
    try (var socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    Event<?> callback = fixture.dispatch("http://localhost:" + port + "/nothing");
    assertEquals(NotSent, callback.type());
    fixture.assertNothingOfTheRequestIsStored(callback.entityId());
  }

  @Test
  public void anInvalidResponseIsToldTheProcessInTheSessionAndNotStored() {
    var fixture = Fixture.create();
    Event<?> rejected = fixture.dispatch(respond(422, "garbage"));
    assertEquals(InvalidRejected, rejected.type());
    fixture.assertNothingOfTheRequestIsStored(rejected.entityId());

    var other = Fixture.create();
    Event<?> unknown = other.dispatch(respond(200, "garbage"));
    assertEquals(InvalidUnknown, unknown.type());
    other.assertNothingOfTheRequestIsStored(unknown.entityId());
  }

  /// A request without a payload, e.g. a GET request, is sent without a body by an outbox with a payload type which
  /// can't marshal null, such as `DataType.string()`
  @Test
  public void aRequestWithoutAPayloadIsSentWithoutABody() {
    var received = new CopyOnWriteArrayList<String>();
    String path = "/" + UUID.randomUUID();
    server.createContext(path, exchange -> {
      received.add(exchange.getRequestMethod() + " " + exchange.getRequestBody().readAllBytes().length);
      byte[] bytes = "world".getBytes();
      exchange.sendResponseHeaders(200, bytes.length);
      exchange.getResponseBody().write(bytes);
      exchange.close();
    });
    var fixture = Fixture.create(DataType.string(), uri -> HttpRequest.create(GET, URI.create(uri), Headers.of(), (String) null));
    Event<?> callback = fixture.dispatch(uri(path));
    assertEquals(Accepted, callback.type());
    assertThat(received).containsExactly("GET 0");
  }

  /// A request whose payload can't be marshalled fails the transition dispatching it, as it would fail the same way
  /// at every attempt to send it, rather than being told the process as one which may have been sent
  @Test
  public void aRequestWhosePayloadCantBeMarshalledFailsTheDispatch() {
    var received = new CopyOnWriteArrayList<String>();
    String path = "/" + UUID.randomUUID();
    server.createContext(path, exchange -> {
      received.add(exchange.getRequestMethod());
      exchange.sendResponseHeaders(200, -1);
      exchange.close();
    });
    var fixture = Fixture.create(HttpTransportTest.unmarshallable(), NotStoredAtMostOnceTest::request);
    assertThatThrownBy(() -> fixture.dispatch(uri(path)))
        .hasStackTraceContaining("The payload of the request message can't be marshalled");
    assertThat(received).isEmpty();
  }

  @Test
  public void aRequestNotStoredIsAnEntityTypeNotStored() {
    assertThat(builder(null).notStored().build("Fetch", UUID.randomUUID())).isInstanceOf(EntityType.NotStored.class);
  }

  /// Nothing is stored to mask
  @Test
  public void aRequestNotStoredCantBeMasked() {
    assertThatThrownBy(() -> builder(null).masking(Masking.responseBody()).notStored().build("Fetch", UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Fetch isn't stored");
    var transportBuilder = AtMostOnceBuilder.of(
            (String _, Duration _) -> Mono.<String>empty(),
            DataType.string(),
            DataType.string(),
            DataType.string()
        )
        .replyParser((_, w) -> valid(w))
        .isAccepted(_ -> true)
        .isRejected(_ -> false)
        .isRejectedByInvalidReply(_ -> false)
        .masking(m -> m, w -> w, v -> v);
    assertThatThrownBy(() -> transportBuilder.notStored().build("Fetch", UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Fetch isn't stored");
  }

  /// A rollback finds the request it rolls back in the event log, so no rollback outbox can be given
  @Test
  public void aRequestNotStoredCantBeRolledBack() {
    assertThat(methodNames(HttpAtMostOnceBuilder.NotStoredBuildStep.class)).containsOnly("build");
    assertThat(methodNames(AtMostOnceBuilder.NotStoredBuilder.class)).containsOnly("build");
    var exchange = builder(null).notStored().build("Fetch", UUID.randomUUID());
    assertThatThrownBy(() -> exchange.withRollback((_, _) -> Mono.empty()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Fetch isn't stored");
  }

  /// A batch is assembled across sessions
  @Test
  public void aRequestNotStoredCantBeBatched() {
    var exchange = builder(null).notStored().build("Fetch", UUID.randomUUID());
    assertThatThrownBy(() -> BatchedAtMostOnceDispatcher.of(exchange, (String uri) -> new BatchedRequest<>(request(uri), UUID.randomUUID())))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Fetch isn't stored");
    assertEquals(exchange, AtMostOnceDispatcher.of(exchange, NotStoredAtMostOnceTest::request).outbox());
  }

  private static List<String> methodNames(Class<?> type) {
    return Arrays.stream(type.getDeclaredMethods()).filter(m -> !m.isSynthetic()).map(java.lang.reflect.Method::getName).distinct().toList();
  }
}
