package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.core.BuiltinEventTypes.EventsRolledBack;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.EventTrigger.trigger;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.assemble;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.core.Validated.invalid;
import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.HttpRequest.Method.POST;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.InvalidReplyReceived;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.SendFailed;
import static com.github.thxmasj.backend.http.outbox.HttpEventTypes.NoAccessToken;
import static com.github.thxmasj.backend.http.outbox.HttpEventTypes.ConnectionFailed;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.NotSentInTime;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.SendNotScheduled;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.TimeoutExpired;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.EventType.Rollback.Data;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.DelaySpecification;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.core.EventReference;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Severity;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.TransitionModelBuilder.TransitionContext;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.internal.Transaction;
import com.github.thxmasj.backend.core.internal.TransitionStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.DelayedTriggerStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.InputStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.TriggerStep;
import com.github.thxmasj.backend.core.internal.database.Storage;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.Masking;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.core.test.Init;
import com.github.thxmasj.backend.transport.outbox.AtLeastOnce;
import com.github.thxmasj.backend.transport.outbox.AtLeastOnceDispatcher;
import com.github.thxmasj.backend.transport.outbox.AtMostOnce;
import com.github.thxmasj.backend.transport.outbox.AtMostOnceWithRollbackDispatcher;
import com.github.thxmasj.backend.transport.outbox.BatchedAtMostOnceDispatcher;
import com.github.thxmasj.backend.transport.outbox.DispatchContext;
import com.github.thxmasj.backend.transport.outbox.OutboxRequest;
import com.github.thxmasj.backend.transport.outbox.OutboxRequest.BatchedRequest;
import com.github.thxmasj.backend.http.HttpDataType;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

public class HttpOutboxTest {

  enum States implements State {
    WaitingForResponse,
    Done
  }
  static HttpServer server;

  @BeforeAll
  public static void setup() throws IOException {
    server = Init.httpServer();
  }

  /// A state machine of the process with the outbox requests, which events are also triggered on directly by the tests
  private static StateMachine stateMachine(EntityType process, List<? extends EntityType> outboxes) {
    var entityTypes = new ArrayList<EntityType>(outboxes);
    entityTypes.add(process);
    return Init.stateMachine(entityTypes);
  }

  private static <T> HttpRequest<T> requestMessage(String path) {
    return new HttpRequest<>(
        POST,
        URI.create("http://localhost:" + server.getAddress().getPort() + path),
        Headers.of(),
        null
    );
  }

  private static <T> HttpRequest<T> requestMessage(String path, T payload) {
    return HttpRequest.create(
        POST,
        URI.create("http://localhost:" + server.getAddress().getPort() + path),
        payload
    );
  }

  @Test
  public void successfulExchange() {
    var fixture = ProcessType.create();
    Init.addOkContext(server, fixture.path());
    StepVerifier.create(fixture.machine().onEvent(trigger(fixture.processStarted(), fixture.process())))
        .assertNext(event -> assertEquals(fixture.processStarted(), event.type()))
        .assertNext(event -> assertEquals(fixture.processSucceeded(), event.type()))
        .thenCancel().verify();
  }

  @Test
  public void failedExchange() {
    var fixture = ProcessType.create();
    Init.addBadRequestContext(server, fixture.path());
    StepVerifier.create(fixture.machine().onEvent(trigger(fixture.processStarted(), fixture.process())))
        .assertNext(event -> assertEquals(fixture.processStarted(), event.type()))
        .assertNext(event -> assertEquals(fixture.processFailed(), event.type()))
        .thenCancel().verify();
  }

  @Test
  public void unknownExchange() {
    unknownExchange(ProcessType.create());
  }

  private Event<?> unknownExchange(ProcessType fixture) {
    Init.addInternalServerErrorContext(server, fixture.path());
    var events = fixture.machine().onEvent(trigger(fixture.processStarted(), fixture.process()))
        .take(2)
        .collectList()
        .block();
    assertNotNull(events);
    assertEquals(fixture.processStarted(), events.get(0).type());
    assertEquals(fixture.outcomeUndetermined(), events.get(1).type());
    return events.get(1);
  }

  @Test
  public void rollbackOfUnknownExchange() {
    var fixture = ProcessType.create();
    Init.addOkContext(server, fixture.path() + "/rollback");
    var unknown = unknownExchange(fixture);
    var rollback = fixture.machine().onEvent(
        trigger(EventsRolledBack, fixture.process(), unknown.entityId()),
        new Data(0, "Technical")
    ).blockFirst();
    assertNotNull(rollback);
    assertEquals(EventsRolledBack, rollback.type());
  }

  @Test
  public void rollbackOfAcceptedExchange() {
    var fixture = ProcessType.create();
    Init.addOkContext(server, fixture.path());
    Init.addOkContext(server, fixture.path() + "/rollback");
    var events = fixture.machine().onEvent(trigger(fixture.processStarted(), fixture.process()))
        .take(2)
        .collectList()
        .block();
    assertNotNull(events);
    assertEquals(fixture.processStarted(), events.get(0).type());
    assertEquals(fixture.processSucceeded(), events.get(1).type());
    var rollback = fixture.machine().onEvent(
        trigger(EventsRolledBack, fixture.process(), events.get(1).entityId()),
        new Data(0, "Technical")
    ).blockFirst();
    assertNotNull(rollback);
    assertEquals(EventsRolledBack, rollback.type());
  }

  @Test
  public void rollbackOutboxesUsedFromAcceptedAndUnknownStates() {
    var fixture = ProcessType.create();
    var acceptedTransitions = fixture.exchange().transitions().get(AtMostOnce.States.Accepted);
    assertEquals(1, acceptedTransitions.size());
    assertEquals(fixture.exchange().rollbackOnAcceptedOutbox(), acceptedTransitions.getFirst().triggers().getFirst().entityType());

    var unknownTransitions = fixture.exchange().transitions().get(AtMostOnce.States.Unknown);
    assertEquals(1, unknownTransitions.size());
    assertEquals(fixture.exchange().rollbackOnUnknownOutbox(), unknownTransitions.getFirst().triggers().getFirst().entityType());
  }

  @Test
  public void requestDispatchedOutputDataType() {
    var exchange = HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.string())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .contentParser(_ -> valid("response"))
        .isAccepted(_ -> true)
        .isRejected(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .build("ExchangeWithTypedPayload", UUID.randomUUID());

    assertNotNull(exchange.requestDispatched().outputDataType());
    assertEquals("(HTTP request<string>, uuid)", exchange.requestDispatched().outputDataType().name());
  }

  @Test
  public void atLeastOnceRequestDispatchedOutputDataType() {
    var exchange = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.string())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .contentParser(_ -> valid("response"))
        .isAccepted(_ -> true)
        .isFailureTransient(_ -> true)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> true)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build("AtLeastOnceWithTypedPayload", UUID.randomUUID());

    assertNotNull(exchange.requestDispatched().outputDataType());
    assertEquals("(HTTP request<string>, uuid)", exchange.requestDispatched().outputDataType().name());
  }

  @Test
  public void batchedRequestDataTypeRoundTrip() {
    var dataType = BatchedRequest.dataType(HttpDataType.forRequest(DataType.string()));
    var request = new BatchedRequest<>(HttpRequest.create(POST, URI.create("http://localhost/test"), "payload"), UUID.randomUUID());
    assertEquals(request, dataType.unmarshal(dataType.marshal(request)));
  }

  @Test
  public void dispatcherCreatesInputOfBatchedOutbox() {
    var outbox = HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.string())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .contentParser(_ -> valid("response"))
        .isAccepted(_ -> true)
        .isRejected(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .build("BatchedExchange", UUID.randomUUID());
    UUID batchId = UUID.randomUUID();
    BatchedAtMostOnceDispatcher<String, HttpRequest<String>> dispatcher = BatchedAtMostOnceDispatcher.of(
        outbox,
        (String path) -> new BatchedRequest<>(requestMessage(path, "payload"), batchId)
    );

    assertEquals(outbox, dispatcher.outbox());
    assertEquals(outbox.batchedRequestDispatched(), dispatcher.requestDispatched());
    assertEquals(new BatchedRequest<>(requestMessage("/test", "payload"), batchId), dispatcher.input(null, "/test").block());
    assertEquals("(HTTP request<string>, uuid)", outbox.batchedRequestDispatched().inputDataType().name());
  }

  @Test
  public void atMostOnceWithRequestAwareContentParser() {
    var exchange = HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.string())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .contentParser((req, res) -> valid(req.body() + " -> " + res.statusCode()))
        .isAccepted(_ -> true)
        .isRejected(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .build("ExchangeWithRequestAwareContentParser", UUID.randomUUID());

    assertNotNull(exchange.requestDispatched().outputDataType());
    assertEquals("(HTTP request<string>, uuid)", exchange.requestDispatched().outputDataType().name());
  }

  @Test
  public void atLeastOnceWithRequestAwareContentParser() {
    var exchange = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.string())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .contentParser((req, res) -> valid(req.body() + " -> " + res.statusCode()))
        .isAccepted(_ -> true)
        .isFailureTransient(_ -> true)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> true)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build("AtLeastOnceWithRequestAwareContentParser", UUID.randomUUID());

    assertNotNull(exchange.requestDispatched().outputDataType());
    assertEquals("(HTTP request<string>, uuid)", exchange.requestDispatched().outputDataType().name());
  }

  /// The data of the stored events of the type, as text
  private static List<String> stored(String schema, EventType<?, ?> type) {
    return Init.client().sql("SELECT Data FROM \"" + schema + "\".\"Event\" WHERE Type=:type")
        .name("Test.Stored")
        .bind("type", type.id())
        .map(row -> {
          byte[] data = row.get("Data", byte[].class);
          return data != null ? new String(data) : "";
        })
        .all()
        .collectList()
        .block();
  }

  @Test
  public void atMostOnceRequestIsStoredMaskedAndSentWhole() {
    var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
    EntityType process = EntityType.of("Process", UUID.randomUUID(), processTransitions::get);
    EventType<Void, Void> processStarted = EventType.of("Process started", UUID.randomUUID());
    EventType<String, String> processSucceeded = EventType.of("Process succeeded", UUID.randomUUID(), DataType.string(), DataType.string());
    EventType<Void, Void> processFailed = EventType.of("Process failed", UUID.randomUUID());
    String path = "/" + UUID.randomUUID();
    var received = new AtomicReference<String>();
    server.createContext(path, exchange -> {
      received.set(exchange.getRequestHeaders().getFirst("Authorization") + " " + new String(exchange.getRequestBody().readAllBytes()));
      byte[] body = "{\"id_token\":\"t0ken\"}".getBytes();
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    OutboxRequest<HttpRequest<String>> exchange = HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.string())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .processType(process)
        .onNotSent(processFailed)
        .onMissingResponse(processFailed)
        .onInvalidResponseRejection(processFailed)
        .onInvalidResponseUnknown(processFailed)
        .contentParser(res -> valid(res.body() != null ? new String(res.body()) : null))
        .onSuccess(processSucceeded, HttpResponse::body)
        .onFailure(processFailed)
        .isAccepted(r -> r.statusCode() == 200)
        .isRejected(r -> r.statusCode() >= 400)
        .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
        .masking(Masking.formFields("code").andResponseBody())
        .build("MaskedExchange", UUID.fromString("6f2b8d4a-1c3e-4a57-9b0d-e5f7a9c1b368"));
    processTransitions.set(Map.of(
        Begin, List.of(
            onEvent(processStarted).to(States.WaitingForResponse)
                .trigger(exchange.requestDispatched())
                .with(_ -> HttpRequest.create(
                    POST,
                    URI.create("http://localhost:" + server.getAddress().getPort() + path),
                    Headers.of("Authorization", "Basic c2VjcmV0", "Content-Type", "application/x-www-form-urlencoded"),
                    "grant_type=authorization_code&code=s3cret"
                ))
                .on(exchange).identifiedBy(newEntityId())
                .output()
        ),
        States.WaitingForResponse, List.of(
            onEvent(processSucceeded).to(States.Done).assembleInput().output(d -> d),
            onEvent(processFailed).to(States.Done).output()
        ),
        States.Done, List.of()
    ));
    String schema = UUID.randomUUID().toString();
    var entityTypes = new ArrayList<EntityType>(List.of(exchange, process));
    var machine = Init.stateMachine(schema, entityTypes);

    StepVerifier.create(machine.onEvent(trigger(processStarted, process)))
        .assertNext(event -> assertEquals(processStarted, event.type()))
        .assertNext(event -> {
          assertEquals(processSucceeded, event.type());
          // The process is given the whole response
          assertEquals("{\"id_token\":\"t0ken\"}", event.getUnmarshalledData());
        })
        .thenCancel().verify();

    // The request is sent whole
    assertEquals("Basic c2VjcmV0 grant_type=authorization_code&code=s3cret", received.get());
    // but stored masked, with its response
    assertThat(stored(schema, exchange.requestDispatched())).singleElement().satisfies(data -> assertThat(data)
        .contains("Authorization:***", "grant_type=authorization_code&code=***").doesNotContain("s3cret", "c2VjcmV0"));
    var accepted = EventType.of("Request accepted", OutboxRequest.RequestAcceptedId, DataType.string());
    assertThat(stored(schema, accepted)).singleElement().satisfies(data -> assertThat(data).doesNotContain("t0ken").endsWith("***"));
  }

  @Test
  public void successfulExchangeWithRequestAwareContentParser() {
    // The transitions of the process are set after the outbox requests built with it, which they trigger on
    var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
    EntityType process = EntityType.of("Process", UUID.randomUUID(), processTransitions::get);
    EventType<Void, Void> processStarted = EventType.of("Process started", UUID.randomUUID());
    EventType<String, String> processSucceeded = EventType.of("Process succeeded", UUID.randomUUID(), DataType.string(), DataType.string());
    EventType<Void, Void> processFailed = EventType.of("Process failed", UUID.randomUUID());
    String path = "/" + UUID.randomUUID();
    OutboxRequest<HttpRequest<String>> exchange = HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.string())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .processType(process)
        .onNotSent(processFailed)
        .onMissingResponse(processFailed)
        .onInvalidResponseRejection(processFailed)
        .onInvalidResponseUnknown(processFailed)
        .contentParser((req, res) -> valid(req.body() + ":" + res.statusCode()))
        .onSuccess(processSucceeded, HttpResponse::body)
        .onFailure(processFailed)
        .isAccepted(r -> r.statusCode() >= 200 && r.statusCode() <= 299)
        .isRejected(r -> r.statusCode() >= 400 && r.statusCode() <= 499)
        .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
        .build("ExchangeWithRequestAwareContentParser", UUID.fromString("a3778c63-144f-4748-9e8b-cc10ee20db3f"));

    processTransitions.set(Map.of(
        Begin, List.of(
            onEvent(processStarted).to(States.WaitingForResponse)
                .trigger(exchange.requestDispatched()).with(_ -> requestMessage(path, "hello")).on(exchange).identifiedBy(newEntityId())
                .output()
        ),
        States.WaitingForResponse, List.of(
            onEvent(processSucceeded).to(States.Done)
                .assembleInput()
                .output(d -> d),
            onEvent(processFailed).to(States.Done)
                .output()
        ),
        States.Done, List.of()
    ));

    var machine = stateMachine(process, List.of(exchange));

    Init.addOkContext(server, path);
    StepVerifier.create(machine.onEvent(trigger(processStarted, process)))
        .assertNext(event -> assertEquals(processStarted, event.type()))
        .assertNext(event -> {
          assertEquals(processSucceeded, event.type());
          assertArrayEquals("hello:200".getBytes(), event.data());
        })
        .thenCancel().verify();
  }

  @Test
  public void successfulExchangeWithoutRollback() {
    var fixture = ProcessTypeWithoutRollback.create();
    Init.addOkContext(server, fixture.path());
    StepVerifier.create(fixture.machine().onEvent(trigger(fixture.processStarted(), fixture.process())))
        .assertNext(event -> assertEquals(fixture.processStarted(), event.type()))
        .assertNext(event -> assertEquals(fixture.processSucceeded(), event.type()))
        .thenCancel().verify();
  }

  @Test
  public void failedExchangeWithoutRollback() {
    var fixture = ProcessTypeWithoutRollback.create();
    Init.addBadRequestContext(server, fixture.path());
    StepVerifier.create(fixture.machine().onEvent(trigger(fixture.processStarted(), fixture.process())))
        .assertNext(event -> assertEquals(fixture.processStarted(), event.type()))
        .assertNext(event -> assertEquals(fixture.processFailed(), event.type()))
        .thenCancel().verify();
  }

  @Test
  public void defaultInvalidResponseRejection() {
    var fixture = ProcessTypeWithDefaultInvalidResponseRejection.create();
    Init.addBadRequestContext(server, fixture.path());
    StepVerifier.create(fixture.machine().onEvent(trigger(fixture.processStarted(), fixture.process())))
        .assertNext(event -> assertEquals(fixture.processStarted(), event.type()))
        .assertNext(event -> {
          assertEquals(InvalidReplyReceived, event.type());
          assertArrayEquals("Invalid response".getBytes(), event.data());
        })
        .thenCancel().verify();
  }

  @Test
  public void defaultInvalidResponseUnknown() {
    var fixture = ProcessTypeWithDefaultInvalidResponseUnknown.create();
    Init.addBadRequestContext(server, fixture.path());
    StepVerifier.create(fixture.machine().onEvent(trigger(fixture.processStarted(), fixture.process())))
        .assertNext(event -> assertEquals(fixture.processStarted(), event.type()))
        .assertNext(event -> {
          assertEquals(InvalidReplyReceived, event.type());
          assertArrayEquals("Invalid response".getBytes(), event.data());
        })
        .thenCancel().verify();
  }

  @Test
  public void missingResponseTransitionIdentifiesProcessEntity() {
    missingResponseTransitionIdentifiesProcessEntity(TimeoutExpired);
  }

  /// A request which wasn't sent in time certainly wasn't sent, so it is Failed with the callback onNotSent, also when
  /// the outcome is processed without the session of the dispatch
  @Test
  public void notSentInTimeTransitionIdentifiesProcessEntity() {
    var fixture = ProcessType.create();
    transitionIdentifiesProcessEntity(NotSentInTime, AtMostOnce.States.Failed, fixture.processFailed(), fixture);
  }

  /// A request whose action couldn't be started certainly wasn't sent, so it is Failed with the callback onNotSent
  @Test
  public void sendNotScheduledTransitionIdentifiesProcessEntity() {
    var fixture = ProcessType.create();
    transitionIdentifiesProcessEntity(SendNotScheduled, AtMostOnce.States.Failed, fixture.processFailed(), fixture);
  }

  /// A request which wasn't sent as its connection failed, as the transaction dispatching it took too long, as its
  /// action couldn't be started, or as no access token could be had for it, is a warning, unlike one which the receiver
  /// rejected
  @Test
  public void notSentIsAWarning() {
    var inFlight = ProcessType.create().exchange().transitions().get(AtMostOnce.States.InFlight);
    for (var eventType : List.of(ConnectionFailed, NotSentInTime, SendNotScheduled, NoAccessToken))
      assertEquals(
          Severity.Warning,
          inFlight.stream().filter(t -> t.eventType().equals(eventType)).findFirst().orElseThrow().severity(),
          eventType::name
      );
  }

  /// A request for which no access token could be had is as one which wasn't sent in time
  @Test
  public void noAccessTokenTransitionIdentifiesProcessEntity() {
    var fixture = ProcessType.create();
    transitionIdentifiesProcessEntity(NoAccessToken, AtMostOnce.States.Failed, fixture.processFailed(), fixture);
  }

  /// A failure of the exchange other than a timeout or a connection is handled as a timeout, as the request may have
  /// been handled, also when the outcome is processed without the session of the dispatch
  @Test
  public void exchangeFailedTransitionIsAMissingResponseIdentifyingTheProcessEntity() {
    missingResponseTransitionIdentifiesProcessEntity(SendFailed);
  }

  /// An AtLeastOnce request whose send failed is retried, as one whose timeout expired
  @Test
  public void atLeastOnceSendFailedIsRetriedAsATimeout() {
    assertHandledAlike(atLeastOnceInFlight(), SendFailed, TimeoutExpired);
  }

  /// An AtLeastOnce request which wasn't sent in time, whose action couldn't be started, or for which no access token
  /// could be had, is retried, as one whose connection failed
  @Test
  public void atLeastOnceRequestNotSentIsRetriedAsAFailedConnection() {
    var inFlight = atLeastOnceInFlight();
    assertHandledAlike(inFlight, NotSentInTime, ConnectionFailed);
    assertHandledAlike(inFlight, SendNotScheduled, ConnectionFailed);
    assertHandledAlike(inFlight, NoAccessToken, ConnectionFailed);
  }

  private static void assertHandledAlike(
      List<TransitionModel<?, ?>> inFlight,
      EventType<?, ?> eventType,
      EventType<?, ?> asEventType
  ) {
    var transition = inFlight.stream().filter(t -> t.eventType().equals(eventType)).findFirst().orElseThrow();
    var as = inFlight.stream().filter(t -> t.eventType().equals(asEventType)).findFirst().orElseThrow();
    assertEquals(as.toState(), transition.toState());
    assertEquals(
        accepting(as).map(t -> t.toState()).toList(),
        accepting(transition).map(t -> t.toState()).toList()
    );
  }

  private static List<TransitionModel<?, ?>> atLeastOnceInFlight() {
    AtLeastOnce<HttpRequest<Void>> alo = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.none())
        .repeatMessageCreator((_, o) -> o)
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .inflightTimeout(Duration.ofSeconds(7))
        .processType(EntityType.of("Process", UUID.randomUUID(), Map::of))
        .contentParser(_ -> valid(null))
        .isAccepted(r -> r.statusCode() == 200)
        .isFailureTransient(_ -> true)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> true)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build("ALOInFlight", UUID.randomUUID());
    return alo.transitions().get(AtLeastOnce.States.InFlight);
  }

  private void missingResponseTransitionIdentifiesProcessEntity(EventType<Void, Void> eventType) {
    var fixture = ProcessType.create();
    transitionIdentifiesProcessEntity(eventType, AtMostOnce.States.Unknown, fixture.responseMissed(), fixture);
  }

  /// The transition of the outcome from InFlight goes to the state and triggers the callback on the process which
  /// dispatched the request, found from the dispatch event
  private void transitionIdentifiesProcessEntity(
      EventType<Void, Void> eventType,
      State toState,
      EventType<Void, Void> callback,
      ProcessType fixture
  ) {
    var inFlightTransitions = fixture.exchange().transitions().get(AtMostOnce.States.InFlight);
    @SuppressWarnings("unchecked")
    TransitionModel<Void, Void> timeoutTransition = (TransitionModel<Void, Void>) inFlightTransitions.stream()
        .filter(t -> t.eventType().equals(eventType))
        .findFirst()
        .orElseThrow();
    assertEquals(toState, timeoutTransition.toState());
    assertEquals(1, timeoutTransition.triggers().size());
    var trigger = timeoutTransition.triggers().getFirst();
    assertEquals(callback, trigger.eventType());
    assertEquals(fixture.process(), trigger.entityType());

    UUID processEntityId = UUID.randomUUID();
    @SuppressWarnings("unchecked")
    EventType<HttpRequest<Void>, Tuple2<HttpRequest<Void>, UUID>> reqDispatchedType = (EventType<HttpRequest<Void>, Tuple2<HttpRequest<Void>, UUID>>) (Object) fixture.exchange().requestDispatched();
    var reqDispatchedEvent = new Event<>(
        UUID.randomUUID(),
        1,
        reqDispatchedType,
        Clock.systemUTC(),
        tuple(new HttpRequest<>(POST, URI.create("http://localhost/test"), Headers.of(), null), processEntityId)
    );
    var log = new EventLog(fixture.exchange(), UUID.randomUUID(), List.of(reqDispatchedEvent));
    var initialContext = new InputStep<Void>(null, null, null, timeoutTransition, AtMostOnce.States.InFlight, 2, log, ZonedDateTime.now(), "corr-1", null, fixture.machine(), new Transaction());
    var occ = timeoutTransition.calculate(initialContext).block();
    assertNotNull(occ);

    var triggerContext = (TriggerStep<?, ?>) occ.previous();
    assertNotNull(triggerContext);
    assertEquals(callback, triggerContext.eventTrigger().eventType());
    assertEquals(fixture.process(), triggerContext.eventTrigger().entityType());
  }

  @Test
  public void beginRequestDispatchedOutputsTriggerEntityId() {
    var fixture = ProcessType.create();
    var beginTransitions = fixture.exchange().transitions().get(Begin);
    @SuppressWarnings("unchecked")
    TransitionModel<HttpRequest<Void>, Tuple2<HttpRequest<Void>, UUID>> reqDispatchedTransition = (TransitionModel<HttpRequest<Void>, Tuple2<HttpRequest<Void>, UUID>>) beginTransitions.stream()
        .filter(t -> t.eventType().equals(fixture.exchange().requestDispatched()))
        .findFirst()
        .orElseThrow();

    UUID triggerEntityId = UUID.randomUUID();
    var triggerEvent = new EventReference(triggerEntityId, 1);
    var log = new EventLog(fixture.exchange(), UUID.randomUUID(), List.of());
    var initialContext = new InputStep<>(null, null, triggerEvent, reqDispatchedTransition, Begin, 1, log, ZonedDateTime.now(), "corr-1", HttpOutboxTest.<Void>requestMessage("/test"), fixture.machine(), new Transaction());
    var occ = reqDispatchedTransition.calculate(initialContext).block();
    assertNotNull(occ);
    assertTrue(occ.stepOutput().isAccepted());
    var acceptedEvent = occ.stepOutput().accepted().event();
    assertEquals(fixture.exchange().requestDispatched(), acceptedEvent.type());
    var outputData = acceptedEvent.getUnmarshalledData();
    assertNotNull(outputData);
    assertNotNull(outputData.t1());
    assertEquals(triggerEntityId, outputData.t2());
  }

  @Test
  public void atLeastOnceSuccessTransitionIdentifiesProcessEntity() {
    // The transitions of the process are set after the outbox requests built with it, which they trigger on
    var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
    EntityType process = EntityType.of("Process", UUID.fromString("dda0cc10-3356-4522-8527-ca4f7006c566"), processTransitions::get);
    EventType<Void, Void> processSucceeded = EventType.of("Process succeeded", UUID.fromString("433d18b2-8429-4615-aeb0-5de2240413ea"));
    AtLeastOnce<HttpRequest<Void>> alo = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.none())
        .repeatMessageCreator((_, o) -> o)
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .processType(process)
        .contentParser(_ -> valid(null))
        .onSuccess(processSucceeded)
        .isAccepted(r -> r.statusCode() == 200)
        .isFailureTransient(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> false)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build("ALOExchange", UUID.randomUUID());

    processTransitions.set(Map.of(Begin, List.of(onEvent(processSucceeded).to(States.Done).output())));
    var machine = stateMachine(process, List.of(alo));

    var inFlightTransitions = alo.transitions().get(AtLeastOnce.States.InFlight);
    @SuppressWarnings("unchecked")
    TransitionModel<HttpResponse<byte[]>, ?> responseReceivedTransition = (TransitionModel<HttpResponse<byte[]>, ?>) inFlightTransitions.stream()
        .filter(t -> t.eventType().id().equals(UUID.fromString("cd730efa-286d-4e29-b8bf-55df708fe889"))) // Reply received
        .findFirst()
        .orElseThrow();

    UUID processEntityId = UUID.randomUUID();
    @SuppressWarnings("unchecked")
    EventType<HttpRequest<Void>, Tuple2<HttpRequest<Void>, UUID>> reqDispatchedType = (EventType<HttpRequest<Void>, Tuple2<HttpRequest<Void>, UUID>>) (Object) alo.requestDispatched();
    var reqDispatchedEvent = new Event<>(
        UUID.randomUUID(),
        1,
        reqDispatchedType,
        Clock.systemUTC(),
        tuple(new HttpRequest<>(POST, URI.create("http://localhost/test"), Headers.of(), null), processEntityId)
    );
    var log = new EventLog(alo, UUID.randomUUID(), List.of(reqDispatchedEvent));
    HttpResponse<byte[]> responseMessage = new HttpResponse<>(200, "OK", Headers.of(), null);
    var initialContext = new InputStep<HttpResponse<byte[]>>(null, null, null, responseReceivedTransition, AtLeastOnce.States.InFlight, 2, log, ZonedDateTime.now(), "corr-1", responseMessage, machine, new Transaction());
    var occ = responseReceivedTransition.calculate(initialContext).block();
    assertNotNull(occ);

    TriggerStep<?, ?> triggerContext = null;
    for (TransitionStep<?> c = occ; c != null; c = c.previous()) {
      if (c instanceof TriggerStep<?, ?> tc) {
        triggerContext = tc;
        break;
      }
    }
    assertNotNull(triggerContext);
    assertEquals(processSucceeded, triggerContext.eventTrigger().eventType());
    assertEquals(process, triggerContext.eventTrigger().entityType());
  }

  @Test
  public void atLeastOnceBeginRequestDispatchedOutputsTriggerEntityId() {
    // The transitions of the process are set after the outbox requests built with it, which they trigger on
    var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
    EntityType process = EntityType.of("Process", UUID.fromString("dda0cc10-3356-4522-8527-ca4f7006c566"), processTransitions::get);
    AtLeastOnce<HttpRequest<Void>> alo = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.none())
        .repeatMessageCreator((_, o) -> o)
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .processType(process)
        .contentParser(_ -> valid(null))
        .isAccepted(r -> r.statusCode() == 200)
        .isFailureTransient(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> false)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build("ALOExchange", UUID.randomUUID());

    processTransitions.set(Map.of(Begin, List.of()));
    var machine = stateMachine(process, List.of(alo));

    var beginTransitions = alo.transitions().get(Begin);
    @SuppressWarnings("unchecked")
    TransitionModel<HttpRequest<Void>, Tuple2<HttpRequest<Void>, UUID>> reqDispatchedTransition = (TransitionModel<HttpRequest<Void>, Tuple2<HttpRequest<Void>, UUID>>) beginTransitions.stream()
        .filter(t -> t.eventType().equals(alo.requestDispatched()))
        .findFirst()
        .orElseThrow();

    UUID triggerEntityId = UUID.randomUUID();
    var triggerEvent = new EventReference(triggerEntityId, 1);
    var log = new EventLog(alo, UUID.randomUUID(), List.of());
    var initialContext = new InputStep<>(null, null, triggerEvent, reqDispatchedTransition, Begin, 1, log, ZonedDateTime.now(), "corr-1", HttpOutboxTest.<Void>requestMessage("/test"), machine, new Transaction());
    var occ = reqDispatchedTransition.calculate(initialContext).block();
    assertNotNull(occ);
    assertTrue(occ.stepOutput().isAccepted());
    var acceptedEvent = occ.stepOutput().accepted().event();
    assertEquals(alo.requestDispatched(), acceptedEvent.type());
    var outputData = acceptedEvent.getUnmarshalledData();
    assertNotNull(outputData);
    assertNotNull(outputData.t1());
    assertEquals(triggerEntityId, outputData.t2());
  }

  @Test
  public void atLeastOnceRedispatchedRequestHasInflightTimeout() {
    // The transitions of the process are set after the outbox requests built with it, which they trigger on
    var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
    EntityType process = EntityType.of("Process", UUID.fromString("dda0cc10-3356-4522-8527-ca4f7006c566"), processTransitions::get);
    Duration inflightTimeout = Duration.ofSeconds(7);
    AtLeastOnce<HttpRequest<Void>> alo = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.none())
        .repeatMessageCreator((_, o) -> o)
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .inflightTimeout(inflightTimeout)
        .processType(process)
        .contentParser(_ -> valid(null))
        .isAccepted(r -> r.statusCode() == 200)
        .isFailureTransient(_ -> true)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> true)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build("ALOExchange", UUID.randomUUID());

    processTransitions.set(Map.of(Begin, List.of()));
    var machine = stateMachine(process, List.of(alo));

    @SuppressWarnings("unchecked")
    TransitionModel<Void, HttpRequest<Void>> redispatchedTransition = (TransitionModel<Void, HttpRequest<Void>>) alo.transitions().get(AtLeastOnce.States.Compensating).getFirst();

    @SuppressWarnings("unchecked")
    EventType<HttpRequest<Void>, Tuple2<HttpRequest<Void>, UUID>> reqDispatchedType = (EventType<HttpRequest<Void>, Tuple2<HttpRequest<Void>, UUID>>) (Object) alo.requestDispatched();
    var reqDispatchedEvent = new Event<>(
        UUID.randomUUID(),
        1,
        reqDispatchedType,
        Clock.systemUTC(),
        tuple(new HttpRequest<>(POST, URI.create("http://localhost/test"), Headers.of(), null), UUID.randomUUID())
    );
    UUID requestId = UUID.randomUUID();
    var log = new EventLog(alo, requestId, List.of(reqDispatchedEvent));
    var now = ZonedDateTime.now();
    var initialContext = new InputStep<Void>(null, null, null, redispatchedTransition, AtLeastOnce.States.Compensating, 4, log, now, "corr-1", null, machine, new Transaction());
    var occ = redispatchedTransition.calculate(initialContext).block();
    assertNotNull(occ);

    DelayedTriggerStep<?, ?> delayedTriggerStep = null;
    for (TransitionStep<?> c = occ; c != null; c = c.previous()) {
      if (c instanceof DelayedTriggerStep<?, ?> dc) {
        delayedTriggerStep = dc;
        break;
      }
    }
    assertNotNull(delayedTriggerStep);
    var timeout = delayedTriggerStep.delayedEvent();
    assertEquals(TimeoutExpired, timeout.type());
    assertEquals(requestId, timeout.entityId());
    assertEquals(5, timeout.eventNumber());
    assertEquals(now.plus(inflightTimeout), timeout.after());
  }

  @Test
  public void defaultMissingResponse() {
    var fixture = ProcessTypeWithDefaultMissingResponse.create();
    var inFlightTransitions = fixture.exchange().transitions().get(AtMostOnce.States.InFlight);
    var timeoutTransition = inFlightTransitions.stream()
        .filter(t -> t.eventType().equals(TimeoutExpired))
        .findFirst()
        .orElseThrow();
    assertEquals(1, timeoutTransition.triggers().size());
    assertEquals(TimeoutExpired, timeoutTransition.triggers().getFirst().eventType());
  }

  /// An accepted request is sent again on demand as a retry would send it, as the repeat message creator makes it of
  /// the dispatched request, with the headers the forwarder adds, and is accepted again, so it can be sent again once
  /// more. The process, which is done, isn't told by the success callback again.
  @Test
  public void atLeastOnceAcceptedRequestRedispatched() {
    var redispatched = redispatchAcceptedRequest(
        (_, r) -> HttpRequest.create(r.method(), r.uri(), Headers.of("Message-Id", r.headerValue("Message-Id") + "-again"), r.body() + " again")
    );
    List<String> sent = List.of(redispatched.messageId(), "fixed", "payload");
    List<String> again = List.of(redispatched.messageId() + "-again", "fixed", "payload again");
    assertEquals(List.of(sent, again, again), redispatched.received());
    assertEquals(
        List.of("Request dispatched", "Request accepted", "Request redispatched", "Request accepted", "Request redispatched", "Request accepted"),
        redispatched.log().events().stream().map(e -> e.type().name()).toList()
    );
  }

  /// Without a repeat message creator, an accepted request is sent again as it was dispatched
  @Test
  public void atLeastOnceAcceptedRequestRedispatchedUnchangedWithoutRepeatMessageCreator() {
    var redispatched = redispatchAcceptedRequest(null);
    List<String> sent = List.of(redispatched.messageId(), "fixed", "payload");
    assertEquals(List.of(sent, sent, sent), redispatched.received());
  }

  /// A request given up, here as the receiver rejected it permanently, is sent again on demand, e.g. by a backoffice
  /// handling the requests given up, and when it is accepted, the process is told by the success callback
  @Test
  public void atLeastOnceDeadRequestRedispatched() {
    assertEquals(
        List.of("Request dispatched", "Request rejected permanently", "Request redispatched", "Request accepted"),
        redispatchDeadRequest(false)
    );
  }

  /// A request accepted, redispatched and given up, and then redispatched again and accepted, doesn't tell the process
  /// by the success callback again, as the process was told when the request was first accepted
  @Test
  public void atLeastOnceDeadRequestAcceptedBeforeRedispatched() {
    assertEquals(
        List.of("Request dispatched", "Request accepted", "Request redispatched", "Request rejected permanently", "Request redispatched", "Request accepted"),
        redispatchDeadRequest(true)
    );
  }

  /// Dispatches a request, which ends dead, and redispatches it by a transition of the process, which is then accepted.
  /// The process takes the success callback only when it waits for the response, so a second callback would fail.
  ///
  /// @param acceptedBefore whether the request is accepted, and then redispatched and rejected, before it is dead
  /// @return the names of the events of the request
  private List<String> redispatchDeadRequest(boolean acceptedBefore) {
    // The transitions of the process are set after the outbox requests built with it, which they trigger on
    var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
    EntityType process = EntityType.of("Process", UUID.randomUUID(), processTransitions::get);
    EventType<Void, Void> processStarted = EventType.of("Process started", UUID.randomUUID());
    EventType<Void, Void> processSucceeded = EventType.of("Process succeeded", UUID.randomUUID());
    EventType<Void, Void> redispatchRequested = EventType.of("Redispatch requested", UUID.randomUUID());
    String path = "/" + UUID.randomUUID();
    AtomicInteger status = new AtomicInteger(acceptedBefore ? 200 : 400);
    server.createContext(path, exchange -> {
      exchange.getRequestBody().readAllBytes();
      exchange.sendResponseHeaders(status.get(), -1);
      exchange.close();
    });
    AtLeastOnce<HttpRequest<String>> notification = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.none())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .inflightTimeout(Duration.ofSeconds(10))
        .processType(process)
        .contentParser(_ -> valid(null))
        .onSuccess(processSucceeded)
        .isAccepted(r -> r.statusCode() == 200)
        .isFailureTransient(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> true)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build("Notification", UUID.randomUUID());
    var dispatcher = AtLeastOnceDispatcher.of(
        notification,
        (Void _) -> HttpRequest.create(POST, URI.create("http://localhost:" + server.getAddress().getPort() + path), Headers.of(), "payload")
    );
    processTransitions.set(Map.of(
        Begin, List.of(
            onEvent(processStarted).to(States.WaitingForResponse)
                .assemble(DispatchContext::of)
                .trigger(dispatcher.requestDispatched()).withReactive(d -> dispatcher.input(d, null)).on(dispatcher.outbox()).identifiedBy(newEntityId())
                .output()
        ),
        States.WaitingForResponse, List.of(
            onEvent(processSucceeded).to(States.Done).output(),
            redispatchTransition(redispatchRequested, States.WaitingForResponse, dispatcher)
        ),
        States.Done, List.of(
            redispatchTransition(redispatchRequested, States.Done, dispatcher)
        )
    ));
    String schema = UUID.randomUUID().toString();
    var entityTypes = List.of(process, dispatcher.outbox());
    var machine = Init.stateMachine(schema, entityTypes);
    var storage = Init.storage(schema, entityTypes);

    UUID processId = machine.onEvent(trigger(processStarted, process)).blockFirst(Duration.ofSeconds(10)).entityId();
    if (acceptedBefore) {
      awaitOutboxLog(storage, processId, l -> l.exists(OutboxRequest.requestAccepted()));
      assertEquals(States.Done, awaitProcessState(machine, process, processId, States.Done));
      status.set(400);
      machine.onEvent(trigger(redispatchRequested, process, processId)).blockFirst();
    }
    awaitOutboxLog(storage, processId, l -> l.events().stream().anyMatch(e -> e.type().name().equals("Request rejected permanently")));
    status.set(200);
    machine.onEvent(trigger(redispatchRequested, process, processId)).blockFirst();
    long acceptances = acceptedBefore ? 2 : 1;
    EventLog log = awaitOutboxLog(storage, processId, l -> l.events().stream().filter(e -> e.type().name().equals("Request accepted")).count() == acceptances);
    assertEquals(States.Done, awaitProcessState(machine, process, processId, States.Done));
    return log.events().stream().map(e -> e.type().name()).toList();
  }

  /// An event triggered on the process which it rejects while it waits for the response to a request it dispatched is
  /// tried again, as the success callback may take the process to a state which accepts it. It is accepted once the
  /// callback is stored.
  @Test
  public void eventRejectedWhileWaitingForTheSuccessCallbackIsAcceptedOnceTheCallbackIsStored() {
    var fixture = WaitingProcess.create(true);
    long start = System.nanoTime();
    var visited = fixture.machine().onEvent(trigger(fixture.visited(), fixture.visitor()), fixture.processId())
        .blockFirst(Duration.ofSeconds(10));
    assertNotNull(visited);
    assertEquals(fixture.visited(), visited.type());
    // It was accepted after the response, which the server holds back, not before
    assertTrue(System.nanoTime() - start >= WaitingProcess.RESPONSE_DELAY.toNanos() / 2);
    assertEquals(States.Done, awaitProcessState(fixture.machine(), fixture.process(), fixture.processId(), States.Done));
  }

  /// Without a success callback, nothing the outbox does after the response changes the state of the process, so an
  /// event triggered on the process which it rejects while the request is in flight is rejected at once, and not tried
  /// again until the inflight timeout
  @Test
  public void eventRejectedWhileWaitingForAResponseWithoutCallbackIsRejectedAtOnce() {
    var fixture = WaitingProcess.create(false);
    long start = System.nanoTime();
    assertThatThrownBy(() -> fixture.machine().onEvent(trigger(fixture.visited(), fixture.visitor()), fixture.processId())
        .blockFirst(Duration.ofSeconds(10)))
        .isInstanceOf(StateMachine.RejectedEvent.class);
    assertTrue(System.nanoTime() - start < WaitingProcess.RESPONSE_DELAY.toNanos() / 2);
  }

  /// A process which has dispatched a request to an outbox, which the server holds back the response to, and accepts
  /// the event "Arrived" only once it is done, i.e. after the success callback. A visitor's event [#visited()], given
  /// the id of the process, triggers it.
  record WaitingProcess(
      StateMachine machine,
      EntityType process,
      UUID processId,
      EntityType visitor,
      EventType<UUID, UUID> visited
  ) {

    static final Duration RESPONSE_DELAY = Duration.ofSeconds(2);

    static WaitingProcess create(boolean withCallback) {
      // The transitions of the process are set after the outbox request built with it, which they trigger on
      var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
      EntityType process = EntityType.of("Process", UUID.randomUUID(), processTransitions::get);
      EventType<Void, Void> processStarted = EventType.of("Process started", UUID.randomUUID());
      EventType<Void, Void> processSucceeded = EventType.of("Process succeeded", UUID.randomUUID());
      EventType<Void, Void> arrived = EventType.of("Arrived", UUID.randomUUID());
      EventType<UUID, UUID> visited = EventType.of("Visited", UUID.randomUUID(), DataType.uuid());
      EntityType visitor = EntityType.of("Visitor", UUID.randomUUID(), () -> Map.<State, List<TransitionModel<?, ?>>>of(
          Begin, List.of(
              onEvent(visited).to(States.Done)
                  .assembleInput()
                  .trigger(arrived).on(process).identifiedBy(processId -> entityId(processId))
                  .output(d -> d.t1())
          ),
          States.Done, List.of()
      ));
      String path = "/" + UUID.randomUUID();
      Init.addDelayContext(server, path, RESPONSE_DELAY);
      var builder = HttpOutbox.atLeastOnce()
          .requestPayloadType(DataType.string())
          .responsePayloadType(DataType.none())
          .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
          .inflightTimeout(Duration.ofSeconds(10))
          .processType(process)
          .contentParser(_ -> valid(null));
      AtLeastOnce<HttpRequest<String>> notification = (withCallback ? builder.onSuccess(processSucceeded) : builder)
          .isAccepted(r -> r.statusCode() == 200)
          .isFailureTransient(_ -> false)
          .isRejectedByInvalidResponse(_ -> false)
          .isFailureByInvalidResponseTransient(_ -> false)
          .isAttemptAvailable(_ -> true)
          .backoffAlgorithm(_ -> Duration.ofSeconds(1))
          .build("Notification", UUID.randomUUID());
      var dispatcher = AtLeastOnceDispatcher.of(
          notification,
          (Void _) -> HttpRequest.create(POST, URI.create("http://localhost:" + server.getAddress().getPort() + path), Headers.of(), "payload")
      );
      processTransitions.set(Map.of(
          Begin, List.of(
              onEvent(processStarted).to(States.WaitingForResponse)
                  .assemble(DispatchContext::of)
                  .trigger(dispatcher.requestDispatched()).withReactive(d -> dispatcher.input(d, null)).on(dispatcher.outbox()).identifiedBy(newEntityId())
                  .output()
          ),
          States.WaitingForResponse, List.of(
              onEvent(processSucceeded).to(States.Done).output()
          ),
          States.Done, List.of(
              onEvent(arrived).to(States.Done).output()
          )
      ));
      var machine = Init.stateMachine(UUID.randomUUID().toString(), List.of(process, dispatcher.outbox(), visitor));
      UUID processId = machine.onEvent(trigger(processStarted, process)).blockFirst(Duration.ofSeconds(10)).entityId();
      return new WaitingProcess(machine, process, processId, visitor, visited);
    }
  }

  private static TransitionModel<?, ?> redispatchTransition(EventType<Void, Void> redispatchRequested, State state, AtLeastOnceDispatcher<?, ?> dispatcher) {
    return onEvent(redispatchRequested).to(state)
        .assemble(c -> c.entityId())
        .trigger(dispatcher.requestRedispatched()).on(dispatcher.outbox()).identifiedBy(OutboxRequest::dispatchedBy)
        .output();
  }

  /// The state of the process, once it is the expected one, or after a while
  private static State awaitProcessState(StateMachine machine, EntityType process, UUID processId, State expected) {
    long deadline = System.currentTimeMillis() + 10_000;
    State state;
    do {
      state = machine.onStatus(entityId(processId), process).block();
      if (expected.equals(state))
        return state;
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        throw new RuntimeException(e);
      }
    } while (System.currentTimeMillis() < deadline);
    return state;
  }

  /// A request message with a header the client of the outbox adds itself, e.g. Authorization of a client with an
  /// access token, fails the transition dispatching it, so that it is neither stored nor sent with both
  @Test
  public void requestMessageWithAHeaderTheClientAddsFailsTheDispatch() {
    var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
    EntityType process = EntityType.of("Process", UUID.randomUUID(), processTransitions::get);
    EventType<Void, Void> processStarted = EventType.of("Process started", UUID.randomUUID());
    EventType<Void, Void> processSucceeded = EventType.of("Process succeeded", UUID.randomUUID());
    String path = "/" + UUID.randomUUID();
    List<String> received = new CopyOnWriteArrayList<>();
    server.createContext(path, exchange -> {
      received.add(exchange.getRequestHeaders().getFirst("Authorization"));
      exchange.sendResponseHeaders(200, -1);
      exchange.close();
    });
    AtLeastOnce<HttpRequest<String>> notification = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.none())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build(), () -> "token"))
        .inflightTimeout(Duration.ofSeconds(10))
        .processType(process)
        .contentParser(_ -> valid(null))
        .onSuccess(processSucceeded)
        .isAccepted(r -> r.statusCode() == 200)
        .isFailureTransient(_ -> true)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> true)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build("Notification", UUID.randomUUID());
    var dispatcher = AtLeastOnceDispatcher.of(
        notification,
        (Void _) -> HttpRequest.create(POST, URI.create("http://localhost:" + server.getAddress().getPort() + path), Headers.of("Authorization", "Bearer other"), "payload")
    );
    processTransitions.set(Map.of(
        Begin, List.of(
            onEvent(processStarted).to(States.WaitingForResponse)
                .assemble(DispatchContext::of)
                .trigger(dispatcher.requestDispatched()).withReactive(d -> dispatcher.input(d, null)).on(dispatcher.outbox()).identifiedBy(newEntityId())
                .output()
        ),
        States.WaitingForResponse, List.of(
            onEvent(processSucceeded).to(States.Done).output()
        )
    ));
    var machine = Init.stateMachine(UUID.randomUUID().toString(), List.of(process, dispatcher.outbox()));
    assertThatThrownBy(() -> machine.onEvent(trigger(processStarted, process)).blockLast(Duration.ofSeconds(10)))
        .hasStackTraceContaining("has the header Authorization, which the HTTP client of the outbox adds itself");
    // The transition failed, so nothing was stored for the outbox to send
    assertThat(received).isEmpty();
  }

  private record Redispatched(String messageId, List<List<String>> received, EventLog log) {}

  /// Dispatches a request, which is accepted, and then redispatches it twice by a transition of the process
  ///
  /// @param repeatMessageCreator the repeat message creator of the outbox, or null for none
  private Redispatched redispatchAcceptedRequest(
      BiFunction<TransitionContext<Void>, HttpRequest<String>, HttpRequest<String>> repeatMessageCreator
  ) {
    // The transitions of the process are set after the outbox requests built with it, which they trigger on
    var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
    EntityType process = EntityType.of("Process", UUID.randomUUID(), processTransitions::get);
    EventType<Void, Void> processStarted = EventType.of("Process started", UUID.randomUUID());
    EventType<Void, Void> processSucceeded = EventType.of("Process succeeded", UUID.randomUUID());
    EventType<Void, Void> redispatchRequested = EventType.of("Redispatch requested", UUID.randomUUID());
    String path = "/" + UUID.randomUUID();
    List<List<String>> received = new CopyOnWriteArrayList<>();
    server.createContext(path, exchange -> {
      received.add(List.of(
          exchange.getRequestHeaders().getFirst("Message-Id"),
          exchange.getRequestHeaders().getFirst("Forwarder"),
          new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)
      ));
      exchange.sendResponseHeaders(200, -1);
      exchange.close();
    });
    var netty = new NettyHttpClient(new NettyHttpClientBuilder().build());
    var payloadTypes = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.none());
    AtLeastOnce<HttpRequest<String>> notification = (repeatMessageCreator != null ? payloadTypes.repeatMessageCreator(repeatMessageCreator) : payloadTypes)
        .forwarder((r, maxWait) -> netty.exchange(
            new HttpRequest<>(r.method(), r.uri(), r.headers().with("Forwarder", "fixed"), r.body()),
            maxWait
        ))
        .inflightTimeout(Duration.ofSeconds(10))
        .processType(process)
        .contentParser(_ -> valid(null))
        .onSuccess(processSucceeded)
        .isAccepted(r -> r.statusCode() == 200)
        .isFailureTransient(_ -> true)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> true)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build("Notification", UUID.randomUUID());
    String messageId = UUID.randomUUID().toString();
    var dispatcher = AtLeastOnceDispatcher.of(
        notification,
        (Void _) -> HttpRequest.create(POST, URI.create("http://localhost:" + server.getAddress().getPort() + path), Headers.of("Message-Id", messageId), "payload")
    );
    processTransitions.set(Map.of(
        Begin, List.of(
            onEvent(processStarted).to(States.WaitingForResponse)
                .assemble(DispatchContext::of)
                .trigger(dispatcher.requestDispatched()).withReactive(d -> dispatcher.input(d, null)).on(dispatcher.outbox()).identifiedBy(newEntityId())
                .output()
        ),
        States.WaitingForResponse, List.of(
            onEvent(processSucceeded).to(States.Done).output()
        ),
        // Done doesn't take the success callback, so the request is accepted again without it
        States.Done, List.of(
            onEvent(redispatchRequested).to(States.Done)
                .assemble(c -> c.entityId())
                .trigger(dispatcher.requestRedispatched()).on(dispatcher.outbox()).identifiedBy(OutboxRequest::dispatchedBy)
                .output()
        )
    ));
    String schema = UUID.randomUUID().toString();
    var entityTypes = List.of(process, dispatcher.outbox());
    var machine = Init.stateMachine(schema, entityTypes);
    var storage = Init.storage(schema, entityTypes);

    UUID processId = machine.onEvent(trigger(processStarted, process))
        .takeUntil(e -> e.type().equals(processSucceeded))
        .blockLast(Duration.ofSeconds(10))
        .entityId();
    EventLog log = awaitOutboxLog(storage, processId, l -> l.exists(OutboxRequest.requestAccepted()));
    for (int redispatch = 1; redispatch <= 2; redispatch++) {
      machine.onEvent(trigger(redispatchRequested, process, processId)).blockFirst();
      long accepted = redispatch + 1;
      log = awaitOutboxLog(storage, processId, l -> l.events().stream().filter(e -> e.type().name().equals("Request accepted")).count() == accepted);
    }
    return new Redispatched(messageId, received, log);
  }

  /// What a test reads of an at-least-once request: while a retry is scheduled, after a reply rejecting it transiently,
  /// and once the retry is accepted
  @Test
  public void atLeastOnceReadAccessors() {
    // The transitions of the process are set after the outbox requests built with it, which they trigger on
    var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
    EntityType process = EntityType.of("Process", UUID.randomUUID(), processTransitions::get);
    EventType<Void, Void> processStarted = EventType.of("Process started", UUID.randomUUID());
    EventType<Void, Void> processSucceeded = EventType.of("Process succeeded", UUID.randomUUID());
    String path = "/" + UUID.randomUUID();
    AtomicInteger requests = new AtomicInteger();
    server.createContext(path, exchange -> {
      exchange.getRequestBody().readAllBytes();
      byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
      if (requests.incrementAndGet() == 1) {
        exchange.sendResponseHeaders(503, -1);
      } else {
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
      }
      exchange.close();
    });
    AtLeastOnce<HttpRequest<String>> notification = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.string())
        .responsePayloadType(DataType.string())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .inflightTimeout(Duration.ofSeconds(10))
        .processType(process)
        .contentParser(r -> valid(r.body() != null ? new String(r.body(), StandardCharsets.UTF_8) : null))
        .onSuccess(processSucceeded)
        .isAccepted(r -> r.statusCode() == 200)
        .isFailureTransient(r -> r.statusCode() == 503)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> true)
        .backoffAlgorithm(_ -> Duration.ofSeconds(2))
        .build("Notification", UUID.randomUUID());
    var dispatcher = AtLeastOnceDispatcher.of(
        notification,
        (Void _) -> HttpRequest.create(POST, URI.create("http://localhost:" + server.getAddress().getPort() + path), Headers.of(), "payload")
    );
    processTransitions.set(Map.of(
        Begin, List.of(
            onEvent(processStarted).to(States.WaitingForResponse)
                .assemble(DispatchContext::of)
                .trigger(dispatcher.requestDispatched()).withReactive(d -> dispatcher.input(d, null)).on(dispatcher.outbox()).identifiedBy(newEntityId())
                .output()
        ),
        States.WaitingForResponse, List.of(onEvent(processSucceeded).to(States.Done).output()),
        States.Done, List.of()
    ));
    String schema = UUID.randomUUID().toString();
    var entityTypes = List.of(process, dispatcher.outbox());
    var machine = Init.stateMachine(schema, entityTypes);
    var storage = Init.storage(schema, entityTypes);

    assertEquals(DataType.string(), HttpOutbox.requestPayloadType(notification));
    UUID processId = machine.onEvent(trigger(processStarted, process)).blockFirst(Duration.ofSeconds(10)).entityId();

    EventLog scheduled = awaitOutboxLog(storage, processId, notification::redispatchScheduled);
    // The transient rejection chooses the retry, which is stored instead of it, so no reply is stored
    assertEquals(List.of("Request dispatched", "Retry scheduled"), scheduled.events().stream().map(e -> e.type().name()).toList());
    assertEquals("payload", notification.message(scheduled).body());
    assertEquals(2, notification.attempts(scheduled));
    assertTrue(notification.reply(scheduled).isEmpty());
    assertTrue(notification.redispatchedMessage(scheduled).isEmpty());

    EventLog accepted = awaitOutboxLog(storage, processId, l -> l.exists(OutboxRequest.requestAccepted()));
    assertEquals(2, notification.attempts(accepted));
    assertEquals(false, notification.redispatchScheduled(accepted));
    assertEquals("payload", notification.redispatchedMessage(accepted).orElseThrow().body());
    HttpResponse<?> response = HttpOutbox.response(notification, accepted).orElseThrow();
    assertEquals(200, response.statusCode());
    assertEquals("ok", response.body());

    // Redispatched on demand, the request is in flight again, so the earlier reply is no longer its reply
    EventType<Void, HttpRequest<String>> redispatched = EventType.of(
        "Request redispatched",
        UUID.fromString("a4be4a1a-2b51-42f5-851d-ea3d74504633"),
        DataType.none(),
        HttpDataType.forRequest(DataType.string())
    );
    var inFlightAgain = accepted.withNewEvent(new Event<>(
        accepted.entityId(),
        accepted.lastEventNumber() + 1,
        redispatched,
        Clock.systemUTC(),
        notification.message(accepted)
    ));
    assertTrue(notification.reply(inFlightAgain).isEmpty());
    assertEquals(2, notification.attempts(inFlightAgain));
  }

  /// The reply of an at-most-once request is the valid response it was accepted with, or the response itself if it
  /// wasn't valid
  @Test
  public void atMostOnceReply() {
    var exchange = ProcessType.create().exchange();
    UUID requestId = UUID.randomUUID();
    @SuppressWarnings("unchecked")
    EventType<Object, Object> accepted = (EventType<Object, Object>) OutboxRequest.requestAccepted();
    HttpResponse<Void> valid = new HttpResponse<>(200, "OK", Headers.of(), null);
    var acceptedLog = new EventLog(exchange, requestId, List.of(new Event<>(requestId, 2, accepted, Clock.systemUTC(), valid)));
    assertEquals(Optional.of(valid), HttpOutbox.response(exchange, acceptedLog));

    EventType<Object, HttpResponse<byte[]>> rejectedByInvalid = EventType.of(
        "Request rejected",
        UUID.fromString("402f9bf4-855c-4383-ac54-3375f9d156d1"),
        DataType.unknown(),
        HttpDataType.forResponse()
    );
    HttpResponse<byte[]> invalid = new HttpResponse<>(404, "Not Found", Headers.of(), null);
    var rejectedLog = new EventLog(exchange, requestId, List.of(new Event<>(requestId, 2, rejectedByInvalid, Clock.systemUTC(), invalid)));
    assertEquals(Optional.of(invalid), HttpOutbox.response(exchange, rejectedLog));

    assertTrue(exchange.reply(new EventLog(exchange, requestId, List.of())).isEmpty());
    assertEquals(DataType.none(), HttpOutbox.requestPayloadType(exchange));
  }

  /// The event log of the outbox request the process dispatched, once it satisfies the condition
  private static EventLog awaitOutboxLog(Storage storage, UUID processId, Predicate<EventLog> condition) {
    long deadline = System.currentTimeMillis() + 10_000;
    while (true) {
      EventLog log = storage.entitiesByIndex().execute(processId, OutboxRequest.ProcessReferenced).blockFirst();
      if (log != null && condition.test(log))
        return log;
      if (System.currentTimeMillis() > deadline)
        throw new AssertionError("Outbox request of process " + processId + " not as expected: " + log);
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        throw new RuntimeException(e);
      }
    }
  }

  /// A request which is given up is an error for monitoring, and nothing else of an AtLeastOnce request is
  @Test
  public void atLeastOnceEventsLeadingToDeadAreErrors() {
    AtLeastOnce<HttpRequest<Void>> alo = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.none())
        .repeatMessageCreator((_, o) -> o)
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .inflightTimeout(Duration.ofSeconds(7))
        .processType(EntityType.of("Process", UUID.randomUUID(), Map::of))
        .contentParser(_ -> valid(null))
        .isAccepted(r -> r.statusCode() == 200)
        .isFailureTransient(_ -> true)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> true)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build("ALOExchange", UUID.randomUUID());

    List<TransitionModel<?, ?>> accepting = alo.transitions().values().stream()
        .flatMap(List::stream)
        .flatMap(HttpOutboxTest::accepting)
        .toList();

    assertEquals(
        List.of(
            "Attempts exhausted",
            "Invalid reply received, request rejected permanently",
            "Request rejected permanently"
        ),
        accepting.stream()
            .filter(t -> t.toState() == AtLeastOnce.States.Dead)
            .map(t -> t.eventType().name())
            .distinct()
            .sorted()
            .toList()
    );
    for (TransitionModel<?, ?> transition : accepting)
      assertEquals(
          transition.toState() == AtLeastOnce.States.Dead ? Severity.Error : Severity.Info,
          transition.severity(),
          transition.toString()
      );
  }

  /// The transitions accepting the events of a transition: itself, or the ones it chooses between
  private static Stream<TransitionModel<?, ?>> accepting(TransitionModel<?, ?> transition) {
    return transition.filters().isEmpty() ?
        Stream.of(transition) :
        transition.filters().stream().flatMap(filter -> accepting(filter.alternative().model()));
  }

  record ProcessType(
      EntityType process,
      EventType<Void, UUID> processStarted,
      EventType<Void, Void> processSucceeded,
      EventType<Void, Void> processFailed,
      EventType<Void, Void> responseMissed,
      EventType<Void, Void> outcomeUndetermined,
      AtMostOnce<HttpRequest<Void>, ?> exchange,
      StateMachine machine,
      String path
  ) {
    static ProcessType create() {
      return create(Duration.ofSeconds(10));
    }

    static ProcessType create(Duration inflightTimeout) {
      // The transitions of the process are set after the outbox requests built with it, which they trigger on
      var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
      EntityType process = EntityType.of("Process", UUID.fromString("dda0cc10-3356-4522-8527-ca4f7006c566"), processTransitions::get);
      EventType<Void, UUID> processStarted = EventType.of(
          "Process started", UUID.fromString("dbcf351c-b50e-4789-80e9-f52e2be789cd"),
          DataType.none(), DataType.uuid()
      );
      EventType<Void, Void> processSucceeded = EventType.of("Process succeeded", UUID.fromString("433d18b2-8429-4615-aeb0-5de2240413ea"));
      EventType<Void, Void> processFailed = EventType.of("Process failed", UUID.fromString("0f4b6aea-a9c2-4b33-b315-844a4e32e45b"));
      EventType<Void, Void> responseMissed = EventType.of("Response missed", UUID.fromString("7cd9c1f1-1ce0-4249-a709-5e11ea2f6404"));
      EventType<Void, Void> outcomeUndetermined = EventType.of("Outcome undetermined", UUID.fromString("46cf31dd-56ed-41cb-b2ca-501930a23e44"));
      String path = "/" + UUID.randomUUID();
      AtMostOnce<HttpRequest<Void>, HttpRequest<Void>> Exchange = HttpOutbox.atMostOnce()
          .requestPayloadType(DataType.none())
          .responsePayloadType(DataType.none())
          .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
          .inflightTimeout(inflightTimeout)
          .processType(process)
          .onNotSent(processFailed)
          .onMissingResponse(responseMissed)
          .onInvalidResponseRejection(processFailed)
          .onInvalidResponseUnknown(outcomeUndetermined)
          .contentParser(message -> message.statusCode() == 200 && message.body() == null ? valid((Void) null) : invalid("Invalid response"))
          .onSuccess(processSucceeded)
          .onFailure(processFailed)
          .isAccepted(r -> r.statusCode() >= 200 && r.statusCode() <= 299)
          .isRejected(r -> r.statusCode() >= 400 && r.statusCode() <= 499)
          .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
          .rollbackOnAcceptedOutbox(HttpOutbox.atLeastOnce()
              .requestPayloadType(DataType.none())
              .responsePayloadType(DataType.none())
              .repeatMessageCreator((_, o) -> o)
              .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
              .contentParser(_ -> valid(null))
              .isAccepted(r -> r.statusCode() >= 200 && r.statusCode() <= 299)
              .isFailureTransient(r -> r.statusCode() >= 500 && r.statusCode() <= 599)
              .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
              .isFailureByInvalidResponseTransient(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
              .isAttemptAvailable(c -> Duration.between(c.enqueueTime(), c.now()).compareTo(Duration.ofHours(5)) < 0)
              .backoffAlgorithm(c -> new DelaySpecification(Duration.ofSeconds(10), Duration.ofMinutes(10), Duration.ofHours(5), 1.5).calculateDelay(c.attemptNumber()))
              .build("ExchangeRollbackOnAccepted", UUID.fromString("fd4959b4-5c14-4b7a-8ea5-b559b94f803c"))
          )
          .rollbackOnUnknownOutbox(HttpOutbox.atLeastOnce()
              .requestPayloadType(DataType.none())
              .responsePayloadType(DataType.none())
              .repeatMessageCreator((_, o) -> o)
              .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
              .contentParser(_ -> valid(null))
              .isAccepted(r -> r.statusCode() >= 200 && r.statusCode() <= 299)
              .isFailureTransient(r -> r.statusCode() >= 500 && r.statusCode() <= 599)
              .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
              .isFailureByInvalidResponseTransient(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
              .isAttemptAvailable(c -> Duration.between(c.enqueueTime(), c.now()).compareTo(Duration.ofHours(5)) < 0)
              .backoffAlgorithm(c -> new DelaySpecification(Duration.ofSeconds(10), Duration.ofMinutes(10), Duration.ofHours(5), 1.5).calculateDelay(c.attemptNumber()))
              .build("ExchangeRollbackOnUnknown", UUID.fromString("ec3848a3-4b03-3a69-7d94-a448a83e792b"))
          )
          .build("Exchange", UUID.fromString("a3778c63-144f-4748-9e8b-cc10ee20db3f"));
      AtMostOnceWithRollbackDispatcher<Void, HttpRequest<Void>, Void> dispatcher = AtMostOnceWithRollbackDispatcher.of(
          Exchange,
          (Void _) -> requestMessage(path),
          (_, d) -> Mono.just(requestMessage(d.t2().uri().getPath() + "/rollback"))
      );

      processTransitions.set(Map.of(
          Begin, List.of(
              onEvent(processStarted).to(States.WaitingForResponse)
                  .assemble(DispatchContext::of)
                  .trigger(dispatcher.requestDispatched()).withReactive(d -> dispatcher.input(d, null)).on(dispatcher.outbox()).identifiedBy(newEntityId())
                  .reversible(
                      assemble((log, _) -> log.one(processStarted))
                          .trigger(dispatcher.rollbackDispatched()).on(dispatcher.outbox()).identifiedBy(d -> entityId(d))
                  )
                  .output(d -> d.t2().accepted().event().entityId())
          ),
          States.WaitingForResponse, List.of(
              onEvent(processSucceeded).to(States.Done).output(),
              onEvent(processFailed).to(States.Done).output(),
              onEvent(responseMissed).to(States.Done).output(),
              onEvent(outcomeUndetermined).to(States.Done).output()
          ),
          States.Done, List.of()
      ));

      var machine = stateMachine(process, List.of(dispatcher.outbox()));
      return new ProcessType(process, processStarted, processSucceeded, processFailed, responseMissed, outcomeUndetermined, dispatcher.outbox(), machine, path);
    }

  }

  record ProcessTypeWithoutRollback(
      EntityType process,
      EventType<Void, Void> processStarted,
      EventType<Void, Void> processSucceeded,
      EventType<Void, Void> processFailed,
      StateMachine machine,
      String path
  ) {
    static ProcessTypeWithoutRollback create() {
      // The transitions of the process are set after the outbox requests built with it, which they trigger on
      var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
      EntityType process = EntityType.of("Process", UUID.randomUUID(), processTransitions::get);
      EventType<Void, Void> processStarted = EventType.of("Process started", UUID.randomUUID());
      EventType<Void, Void> processSucceeded = EventType.of("Process succeeded", UUID.randomUUID());
      EventType<Void, Void> processFailed = EventType.of("Process failed", UUID.randomUUID());
      String path = "/" + UUID.randomUUID();
      OutboxRequest<HttpRequest<Void>> Exchange = HttpOutbox.atMostOnce()
          .requestPayloadType(DataType.none())
          .responsePayloadType(DataType.none())
          .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
          .processType(process)
          .onNotSent(processFailed)
          .onMissingResponse(processFailed)
          .onInvalidResponseRejection(processFailed)
          .onInvalidResponseUnknown(processFailed)
          .contentParser(_ -> valid(null))
          .onSuccess(processSucceeded)
          .onFailure(processFailed)
          .isAccepted(r -> r.statusCode() >= 200 && r.statusCode() <= 299)
          .isRejected(r -> r.statusCode() >= 400 && r.statusCode() <= 499)
          .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
          .build("ExchangeWithoutRollback", UUID.fromString("a3778c63-144f-4748-9e8b-cc10ee20db3f"));

      processTransitions.set(Map.of(
          Begin, List.of(
              onEvent(processStarted).to(States.WaitingForResponse)
                  .trigger(Exchange.requestDispatched()).with(_ -> requestMessage(path)).on(Exchange).identifiedBy(newEntityId())
                  .output()
          ),
          States.WaitingForResponse, List.of(
              onEvent(processSucceeded).to(States.Done)
                  .output(),
              onEvent(processFailed).to(States.Done)
                  .output()
          )
      ));

      var machine = stateMachine(process, List.of(Exchange));
      return new ProcessTypeWithoutRollback(process, processStarted, processSucceeded, processFailed, machine, path);
    }

  }

  record ProcessTypeWithDefaultInvalidResponseRejection(
      EntityType process,
      EventType<Void, Void> processStarted,
      StateMachine machine,
      String path
  ) {
    static ProcessTypeWithDefaultInvalidResponseRejection create() {
      // The transitions of the process are set after the outbox requests built with it, which they trigger on
      var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
      EntityType process = EntityType.of("Process", UUID.randomUUID(), processTransitions::get);
      EventType<Void, Void> processStarted = EventType.of("Process started", UUID.randomUUID());
      String path = "/" + UUID.randomUUID();
      OutboxRequest<HttpRequest<Void>> Exchange = HttpOutbox.atMostOnce()
          .requestPayloadType(DataType.none())
          .responsePayloadType(DataType.none())
          .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
          .processType(process)
          .contentParser(_ -> invalid("Invalid response"))
          .isAccepted(_ -> false)
          .isRejected(_ -> false)
          .isRejectedByInvalidResponse(_ -> true)
          .build("ExchangeWithDefaultInvalidResponse", UUID.fromString("a3778c63-144f-4748-9e8b-cc10ee20db3f"));

      processTransitions.set(Map.of(
          Begin, List.of(
              onEvent(processStarted).to(States.WaitingForResponse)
                  .trigger(Exchange.requestDispatched()).with(_ -> requestMessage(path)).on(Exchange).identifiedBy(newEntityId())
                  .output()
          ),
          States.WaitingForResponse, List.of(
              onEvent(InvalidReplyReceived).to(States.Done)
                  .assembleInput()
                  .output(d -> d)
          ),
          States.Done, List.of()
      ));

      var machine = stateMachine(process, List.of(Exchange));
      return new ProcessTypeWithDefaultInvalidResponseRejection(process, processStarted, machine, path);
    }

  }

  record ProcessTypeWithDefaultInvalidResponseUnknown(
      EntityType process,
      EventType<Void, Void> processStarted,
      StateMachine machine,
      String path
  ) {
    static ProcessTypeWithDefaultInvalidResponseUnknown create() {
      // The transitions of the process are set after the outbox requests built with it, which they trigger on
      var processTransitions = new AtomicReference<Map<State, List<TransitionModel<?, ?>>>>();
      EntityType process = EntityType.of("Process", UUID.randomUUID(), processTransitions::get);
      EventType<Void, Void> processStarted = EventType.of("Process started", UUID.randomUUID());
      String path = "/" + UUID.randomUUID();
      OutboxRequest<HttpRequest<Void>> Exchange = HttpOutbox.atMostOnce()
          .requestPayloadType(DataType.<Void>unknown())
          .responsePayloadType(DataType.unknown())
          .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
          .processType(process)
          .contentParser(_ -> invalid("Invalid response"))
          .isAccepted(_ -> false)
          .isRejected(_ -> false)
          .isRejectedByInvalidResponse(_ -> false)
          .build("ExchangeWithDefaultInvalidResponseUnknown", UUID.fromString("a3778c63-144f-4748-9e8b-cc10ee20db3f"));

      processTransitions.set(Map.of(
          Begin, List.of(
              onEvent(processStarted).to(States.WaitingForResponse)
                  .trigger(Exchange.requestDispatched()).with(_ -> requestMessage(path)).on(Exchange).identifiedBy(newEntityId())
                  .output()
          ),
          States.WaitingForResponse, List.of(
              onEvent(InvalidReplyReceived).to(States.Done)
                  .assembleInput()
                  .output(d -> d)
          ),
          States.Done, List.of()
      ));

      var machine = stateMachine(process, List.of(Exchange));
      return new ProcessTypeWithDefaultInvalidResponseUnknown(process, processStarted, machine, path);
    }

  }

  record ProcessTypeWithDefaultMissingResponse(
      EntityType process,
      OutboxRequest<HttpRequest<Void>> exchange
  ) {
    static ProcessTypeWithDefaultMissingResponse create() {
      EntityType process = EntityType.of("Process", UUID.randomUUID(), Map::of);
      String path = "/" + UUID.randomUUID();
      OutboxRequest<HttpRequest<Void>> exchange = HttpOutbox.atMostOnce()
          .requestPayloadType(DataType.<Void>unknown())
          .responsePayloadType(DataType.unknown())
          .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
          .processType(process)
          .contentParser(_ -> valid((Void) null))
          .isAccepted(_ -> true)
          .isRejected(_ -> false)
          .isRejectedByInvalidResponse(_ -> false)
          .build("ExchangeWithDefaultMissingResponse", UUID.fromString("a3778c63-144f-4748-9e8b-cc10ee20db3f"));
      return new ProcessTypeWithDefaultMissingResponse(process, exchange);
    }

  }


  /// Dispatchers of an outbox request with the same rollback message creator share the copy of it with the creator,
  /// which the state machine runs, while another creator makes another copy, with the same id
  @Test
  public void copyWithRollbackMessageCreatorIsMadeOncePerCreator() {
    AtLeastOnce<HttpRequest<Void>> rollback = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.none())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .contentParser(_ -> valid(null))
        .isAccepted(_ -> true)
        .isFailureTransient(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .isFailureByInvalidResponseTransient(_ -> false)
        .isAttemptAvailable(_ -> true)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build("Rollback", UUID.randomUUID());
    AtMostOnce<HttpRequest<Void>, HttpRequest<Void>> request = HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.none())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .processType(EntityType.of("Process", UUID.randomUUID(), Map::of))
        .contentParser(_ -> valid(null))
        .isAccepted(_ -> true)
        .isRejected(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .rollbackOnAcceptedOutbox(rollback)
        .build("Request", UUID.randomUUID());
    BiFunction<DispatchContext, Tuple2<Void, HttpRequest<Void>>, Mono<HttpRequest<Void>>> creator = (_, _) -> Mono.empty();
    var first = AtMostOnceWithRollbackDispatcher.<Void, HttpRequest<Void>, Void, HttpRequest<Void>>of(request, _ -> null, creator);
    var second = AtMostOnceWithRollbackDispatcher.<Void, HttpRequest<Void>, Void, HttpRequest<Void>>of(request, _ -> null, creator);
    var other = AtMostOnceWithRollbackDispatcher.<Void, HttpRequest<Void>, Void, HttpRequest<Void>>of(request, _ -> null, (_, _) -> Mono.empty());

    assertSame(first.outbox(), second.outbox());
    assertNotSame(first.outbox(), other.outbox());
    assertEquals(request.id(), other.outbox().id());
  }

}
