package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.assemble;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.HttpRequest.Method.GET;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.FailedRequestCompleted;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.Request;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.RequestCompleted;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.thxmasj.backend.core.Action;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.InputEvent;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.test.Init;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.HttpServer.Listening;
import com.github.thxmasj.backend.http.outbox.HttpOutbox;
import com.github.thxmasj.backend.http.outbox.NettyHttpClient;
import com.github.thxmasj.backend.http.outbox.NettyHttpClientBuilder;
import com.github.thxmasj.backend.transport.outbox.AtMostOnce;
import com.github.thxmasj.backend.transport.outbox.AtMostOnceWithRollbackDispatcher;
import com.github.thxmasj.backend.transport.outbox.DispatchContext;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/// A page view which stores nothing at all: an inbox request which isn't stored, whose process, an entity type which
/// isn't stored, fetches what the page shows with an outbox request which isn't stored, and responds from its
/// callbacks, in the session of the request
public class NotStoredOutboxRequestTest {

  enum States implements State {Fetching, Shown}

  static final EventType<Void, Void> ArticleViewed = EventType.of("Article viewed", UUID.fromString("0b5e8f2a-6c1d-4a37-9e84-d2f7a3c6b190"));
  static final EventType<String, String> ArticleFetched = EventType.of("Article fetched", UUID.fromString("7d3a1c9e-2f6b-4e58-a0d4-b8e5c2f7a613"), DataType.string());
  static final EventType<Void, Void> ArticleUnavailable = EventType.of("Article unavailable", UUID.fromString("c4f9e2b7-1a8d-4c63-b5e0-a9d3f6c2e847"));

  static HttpServer server;
  static AtMostOnce.NotStored<HttpRequest<Void>> FetchArticle;
  static final EntityType.NotStored Article = EntityType.notStored(
      "Article",
      UUID.fromString("e8a2d6c1-3f9b-4d75-8c04-f1b7e3a9d256"),
      NotStoredOutboxRequestTest::articleTransitions
  );
  static final HttpInboxRequest<Void> ViewArticle = HttpInboxRequest
      .matching(m -> m.requestLine().matches("GET .*/articles/.*"))
      .noContent()
      .notStored()
      .process(ArticleViewed, Article, newEntity())
      .build("ViewArticle", UUID.fromString("5a7c3e1f-9b2d-4f86-a4e0-c3d8b6f1e925"));

  private static Map<State, List<TransitionModel<?, ?>>> articleTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(ArticleViewed).to(States.Fetching)
                .assembleInput()
                .trigger(FetchArticle.requestDispatched()).with(_ -> HttpRequest.create(
                    GET,
                    URI.create("http://localhost:" + server.getAddress().getPort() + "/markdown/" + path.get())
                ))
                .on(FetchArticle).identifiedBy(newEntityId())
                .output()
        ),
        States.Fetching, List.of(
            onEvent(ArticleFetched).to(States.Shown)
                .assemble(c -> tuple(c.input(), c.eventReference()))
                .trigger(RequestCompleted).with(d -> tuple("<html>" + d.t1() + "</html>", d.t2())).on(Request).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t1()),
            onEvent(ArticleUnavailable).to(States.Shown)
                .assemble(c -> c.eventReference())
                .trigger(FailedRequestCompleted).with(r -> tuple("Article unavailable", r)).on(Request).identifiedBy(entityIdFromSession())
                .output()
        ),
        States.Shown, List.of()
    );
  }

  /// The path of the Markdown the next view fetches, which the server answers in time, or too late
  static final AtomicReference<String> path = new AtomicReference<>("fast");

  private static String schema;
  private static StateMachine stateMachine;
  private static HttpInbox inbox;

  @BeforeAll
  public static void setUp() throws IOException {
    // A thread for each request, as one the server delays mustn't hold up those of the other tests
    server = HttpServer.create(new InetSocketAddress(0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    server.createContext("/markdown/fast", exchange -> {
      byte[] body = "# Hello".getBytes();
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    Init.addDelayContext(server, "/markdown/slow", Duration.ofSeconds(3));
    FetchArticle = HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.string())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .inflightTimeout(Duration.ofMillis(500))
        .processType(Article)
        .onNotSent(ArticleUnavailable)
        .onMissingResponse(ArticleUnavailable)
        .onInvalidResponseRejection(ArticleUnavailable)
        .onInvalidResponseUnknown(ArticleUnavailable)
        .contentParser(response -> valid(new String(response.body())))
        .onSuccess(ArticleFetched, HttpResponse::body)
        .onFailure(ArticleUnavailable)
        .isAccepted(r -> r.statusCode() == 200)
        .isRejected(r -> r.statusCode() >= 400)
        .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
        .notStored()
        .build("FetchArticle", UUID.fromString("9e1b4d7a-5c2f-4a86-b3e9-d6a0c8f2e571"));
    schema = UUID.randomUUID().toString();
    inbox = HttpInbox.of(List.of(ViewArticle));
    stateMachine = Init.stateMachine(schema, inbox.entityTypes());
  }

  private static HttpResponse<byte[]> view(NettyHttpServer inboxServer) throws IOException {
    Listening listener = inboxServer.listen(0);
    try {
      return new NettyHttpClient(new NettyHttpClientBuilder().build())
          .exchange(new HttpRequest<>(
              GET,
              URI.create("http://localhost:" + listener.port() + "/articles/" + UUID.randomUUID()),
              Headers.of(),
              null
          ), Duration.ofSeconds(10))
          .block(Duration.ofSeconds(10));
    } finally {
      listener.close();
    }
  }

  /// The rows of the table of the schema
  private static List<UUID> rows(String table) {
    return Init.client().sql("SELECT EntityId FROM \"" + schema + "\".\"" + table + "\"")
        .name("Test.Rows")
        .map(row -> row.get("EntityId", UUID.class))
        .all()
        .collectList()
        .block();
  }

  private static void assertNothingIsStored() {
    for (String table : List.of("Entity", "Event", "IndexEvent", "IdEvent", "DelayedTrigger"))
      assertThat(rows(table)).as(table).isEmpty();
  }

  @Test
  public void aViewFetchingWhatItShowsWithARequestNotStoredStoresNothing() throws IOException {
    path.set("fast");
    HttpResponse<byte[]> response = view(new NettyHttpServer(stateMachine, inbox, Duration.ofSeconds(5)));
    assertEquals(201, response.statusCode());
    assertThat(new String(response.body())).contains("<html># Hello</html>");
    assertNothingIsStored();
  }

  /// The inflight timeout of the request is shorter than the response timeout, so the process answers before the
  /// listener answers 504 Gateway Timeout
  @Test
  public void aViewWhoseFetchTimesOutIsAnsweredByTheProcess() throws IOException {
    path.set("slow");
    HttpResponse<byte[]> response = view(new NettyHttpServer(stateMachine, inbox, Duration.ofSeconds(5)));
    assertThat(response.statusCode()).isNotEqualTo(504).isGreaterThanOrEqualTo(500);
    assertThat(new String(response.body())).contains("Article unavailable");
    assertNothingIsStored();
  }

  static final EventType<Void, Void> OrderPlaced = EventType.of("Order placed", UUID.fromString("2f8c4a1e-7b3d-4e95-a6c0-d1e9b5f3a748"));
  static final EventType<Void, Void> OrderDue = EventType.of("Order due", UUID.fromString("a6d2e8f4-0c7b-4a19-b3e5-f9c1d7a2b864"));
  static final EventType<Void, Void> OrderChecked = EventType.of("Order checked", UUID.fromString("d1b7f3a9-4e2c-4d80-9a6f-c5e3b1d8f027"));

  /// A stored order, which checks itself later, by a delayed trigger, with a slow request which isn't stored
  static final EntityType Order = EntityType.of("Order", UUID.fromString("6c0e4a8d-2b9f-4f71-8d35-b7a1e9c3f560"), NotStoredOutboxRequestTest::orderTransitions);

  private static Map<State, List<TransitionModel<?, ?>>> orderTransitions() {
    return Map.of(
      Begin, List.of(
          onEvent(OrderPlaced).to(States.Fetching)
              .assembleInput()
              .trigger(OrderDue).after(_ -> Duration.ofHours(1))
              .output()
      ),
      States.Fetching, List.of(
          onEvent(OrderDue).toSelf()
              .assembleInput()
              .trigger(CheckOrder.requestDispatched()).with(_ -> HttpRequest.<Void>create(GET, URI.create("http://localhost:1/check")))
              .on(CheckOrder).identifiedBy(newEntityId())
              .output(),
          onEvent(OrderChecked).to(States.Shown).output()
      ),
      States.Shown, List.of()
    );
  }

  static final AtMostOnce.NotStored<HttpRequest<Void>> CheckOrder = HttpOutbox.atMostOnce()
      .requestPayloadType(DataType.none())
      .responsePayloadType(DataType.none())
      .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
      .inflightTimeout(Duration.ofMinutes(1))
      .processType(Order)
      .onNotSent(OrderChecked)
      .onMissingResponse(OrderChecked)
      .onInvalidResponseRejection(OrderChecked)
      .onInvalidResponseUnknown(OrderChecked)
      .contentParser(_ -> valid(null))
      .onSuccess(OrderChecked)
      .onFailure(OrderChecked)
      .isAccepted(r -> r.statusCode() == 200)
      .isRejected(r -> r.statusCode() >= 400)
      .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
      .notStored()
      .build("CheckOrder", UUID.fromString("f3a9c5e1-8d4b-4c27-b0f6-e2d8a4c6b193"));

  /// The slow request is dispatched in a session of its own, by the delayed trigger, so the response timeout of the
  /// listener plays no part in it
  @Test
  public void aSlowRequestNotStoredDispatchedInASessionOfItsOwnIsNotRefused() {
    var orders = HttpInbox.of(List.of(HttpInboxRequest
        .matching(m -> m.requestLine().matches("POST .*/orders"))
        .noContent()
        .notStored()
        .process(OrderPlaced, Order, newEntity())
        .build("PlaceOrder", UUID.fromString("8e4b0d6f-3a1c-4b58-9f27-c6d2e0a8f415"))));
    var machine = Init.stateMachine(UUID.randomUUID().toString(), orders.entityTypes());
    assertThat(EntityType.reachable(orders.entityTypes())).contains(CheckOrder);
    new NettyHttpServer(machine, orders, Duration.ofSeconds(5));
  }

  static final EventType<Void, UUID> BookingRequested = EventType.of("Booking requested", UUID.fromString("4b8e2c6a-1d9f-4a73-b5e0-c7f3a1d9e842"), DataType.none(), DataType.uuid());
  static final EventType<Void, Void> BookingAnswered = EventType.of("Booking answered", UUID.fromString("e7c3a9f5-2b1d-4e86-9a40-d8b6f2c4a137"));
  static final EventType<Void, Void> BookingReleased = EventType.of("Booking released", UUID.fromString("1f5d9b3e-7a2c-4c68-8e14-a3f7d1b5c926"));

  /// A stored booking, which reserves with a stored request in the session of the request booking it, and audits the
  /// release with a slow request which isn't stored, if the reservation is ever rolled back, which the booking does when
  /// it is reversed, in a later session
  static final EntityType Booking = EntityType.of("Booking", UUID.fromString("6a0c4e8b-3f7d-4d29-b1e5-c9a3f7d1b284"), NotStoredOutboxRequestTest::bookingTransitions);

  private static Map<State, List<TransitionModel<?, ?>>> bookingTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(BookingRequested).to(States.Fetching)
                .assemble(DispatchContext::of)
                .trigger(Reserve.requestDispatched()).withReactive(d -> Reserve.input(d, null)).on(Reserve.outbox()).identifiedBy(newEntityId())
                .reversible(
                    assemble((log, _) -> log.one(BookingRequested))
                        .trigger(Reserve.rollbackDispatched()).on(Reserve.outbox()).identifiedBy(d -> entityId(d))
                )
                .output(d -> d.t2().accepted().event().entityId())
        ),
        States.Fetching, List.of(
            onEvent(BookingAnswered).to(States.Shown).output(),
            onEvent(BookingReleased).toSelf()
                .assembleInput()
                .trigger(AuditRelease.requestDispatched()).with(_ -> HttpRequest.<Void>create(GET, URI.create("http://localhost:1/audit")))
                .on(AuditRelease).identifiedBy(newEntityId())
                .output()
        ),
        States.Shown, List.of()
    );
  }

  static final AtMostOnceWithRollbackDispatcher<Void, HttpRequest<Void>, Void> Reserve = AtMostOnceWithRollbackDispatcher.of(
      HttpOutbox.atMostOnce()
          .requestPayloadType(DataType.none())
          .responsePayloadType(DataType.none())
          .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
          .inflightTimeout(Duration.ofMillis(500))
          .processType(Booking)
          .onNotSent(BookingAnswered)
          .onMissingResponse(BookingAnswered)
          .onInvalidResponseRejection(BookingAnswered)
          .onInvalidResponseUnknown(BookingAnswered)
          .contentParser(_ -> valid(null))
          .onSuccess(BookingAnswered)
          .onFailure(BookingAnswered)
          .isAccepted(r -> r.statusCode() == 200)
          .isRejected(r -> r.statusCode() >= 400)
          .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
          .rollbackOnUnknownOutbox(HttpOutbox.atLeastOnce()
              .requestPayloadType(DataType.none())
              .responsePayloadType(DataType.none())
              .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
              .processType(Booking)
              .contentParser(_ -> valid(null))
              .onSuccess(BookingReleased)
              .isAccepted(r -> r.statusCode() == 200)
              .isFailureTransient(r -> r.statusCode() >= 500)
              .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
              .isFailureByInvalidResponseTransient(_ -> false)
              .isAttemptAvailable(_ -> false)
              .backoffAlgorithm(_ -> Duration.ofSeconds(10))
              .build("Release", UUID.fromString("c8e2a6f0-4b9d-4e37-a1c5-d3f9b7e1a462"))
          )
          .build("Reserve", UUID.fromString("b2e6a0c4-9d3f-4b17-a5c8-f1d7e3b9a650")),
      (Void _) -> HttpRequest.<Void>create(GET, URI.create("http://localhost:1/reserve")),
      (_, d) -> Mono.just(HttpRequest.<Void>create(GET, URI.create("http://localhost:1/release")))
  );

  static final AtMostOnce.NotStored<HttpRequest<Void>> AuditRelease = HttpOutbox.atMostOnce()
      .requestPayloadType(DataType.none())
      .responsePayloadType(DataType.none())
      .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
      .inflightTimeout(Duration.ofMinutes(1))
      .processType(Booking)
      .onNotSent(BookingAnswered)
      .onMissingResponse(BookingAnswered)
      .onInvalidResponseRejection(BookingAnswered)
      .onInvalidResponseUnknown(BookingAnswered)
      .contentParser(_ -> valid(null))
      .onSuccess(BookingAnswered)
      .onFailure(BookingAnswered)
      .isAccepted(r -> r.statusCode() == 200)
      .isRejected(r -> r.statusCode() >= 400)
      .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
      .notStored()
      .build("AuditRelease", UUID.fromString("9d3f7b1e-5a2c-4c86-b0e4-a6c2e8f4d175"));

  /// Only the outcomes of the stored request's action are processed in the session of the request, not the rollback
  /// which its state while the outcome is on its way accepts too, so the slow request the rollback leads to plays no
  /// part
  @Test
  public void aSlowRequestNotStoredWhichOnlyARollbackLaterLeadsToIsNotRefused() {
    var bookings = HttpInbox.of(List.of(HttpInboxRequest
        .matching(m -> m.requestLine().matches("POST .*/bookings"))
        .noContent()
        .notStored()
        .process(BookingRequested, Booking, newEntity())
        .build("Book", UUID.fromString("3e7a1c5f-9b4d-4f28-8c06-e2a8d4b6f913"))));
    var machine = Init.stateMachine(UUID.randomUUID().toString(), bookings.entityTypes());
    assertThat(EntityType.reachable(bookings.entityTypes())).contains(AuditRelease);
    new NettyHttpServer(machine, bookings, Duration.ofSeconds(5));
  }

  static final EventType<Void, Void> QuoteRequested = EventType.of("Quote requested", UUID.fromString("5c1e7a3f-8b2d-4e69-a4f0-d7b3c9e1a528"));
  static final EventType<Void, Void> FirstPriced = EventType.of("First priced", UUID.fromString("a9f5d1b7-3c8e-4a24-9b60-e2c6a8f4d317"));
  static final EventType<Void, Void> SecondPriced = EventType.of("Second priced", UUID.fromString("2d8b4f0a-6e3c-4b95-8a17-f5c1e9d3b746"));

  /// A quote which isn't stored, priced by two requests which aren't stored, one after the other, in the session of
  /// the request for it
  static final EntityType.NotStored Quote = EntityType.notStored("Quote", UUID.fromString("e4a0c6b2-1f9d-4d38-b5e7-c3a9f1d5b862"), NotStoredOutboxRequestTest::quoteTransitions);

  private static Map<State, List<TransitionModel<?, ?>>> quoteTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(QuoteRequested).to(States.Fetching)
                .assembleInput()
                .trigger(PriceFirst.requestDispatched()).with(_ -> HttpRequest.<Void>create(GET, URI.create("http://localhost:1/first")))
                .on(PriceFirst).identifiedBy(newEntityId())
                .output()
        ),
        States.Fetching, List.of(
            onEvent(FirstPriced).to(States.Shown)
                .assembleInput()
                .trigger(PriceSecond.requestDispatched()).with(_ -> HttpRequest.<Void>create(GET, URI.create("http://localhost:1/second")))
                .on(PriceSecond).identifiedBy(newEntityId())
                .output()
        ),
        States.Shown, List.of(onEvent(SecondPriced).toSelf().output())
    );
  }

  static final AtMostOnce.NotStored<HttpRequest<Void>> PriceFirst = pricing("PriceFirst", UUID.fromString("7b3d9f5a-2c6e-4f81-a0d4-b8e2c6a0f493"), FirstPriced);
  static final AtMostOnce.NotStored<HttpRequest<Void>> PriceSecond = pricing("PriceSecond", UUID.fromString("c0e6a2d8-4f1b-4a57-9c39-d1f7b3e5a684"), SecondPriced);

  private static AtMostOnce.NotStored<HttpRequest<Void>> pricing(String name, UUID id, EventType<Void, Void> priced) {
    return HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.none())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .inflightTimeout(Duration.ofSeconds(3))
        .processType(Quote)
        .onNotSent(priced)
        .onMissingResponse(priced)
        .onInvalidResponseRejection(priced)
        .onInvalidResponseUnknown(priced)
        .contentParser(_ -> valid(null))
        .onSuccess(priced)
        .onFailure(priced)
        .isAccepted(r -> r.statusCode() == 200)
        .isRejected(r -> r.statusCode() >= 400)
        .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
        .notStored()
        .build(name, id);
  }

  private static HttpInbox quotes() {
    return HttpInbox.of(List.of(HttpInboxRequest
        .matching(m -> m.requestLine().matches("GET .*/quotes"))
        .noContent()
        .notStored()
        .process(QuoteRequested, Quote, newEntity())
        .build("GetQuote", UUID.fromString("8f4a0e6c-5d2b-4c73-b9e1-a6d2f8c4e057"))));
  }

  /// Each request may take 3 s, so the second one's outcome may come 6 s into the session, after the response timeout
  @Test
  public void requestsNotStoredOneAfterTheOtherWhichTogetherMayTakeLongerThanTheResponseTimeoutAreRefused() {
    var quotes = quotes();
    var machine = Init.stateMachine(UUID.randomUUID().toString(), quotes.entityTypes());
    assertThatThrownBy(() -> new NettyHttpServer(machine, quotes, Duration.ofSeconds(5)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("PriceSecond")
        .hasMessageContaining("after the actions before it");
    new NettyHttpServer(machine, quotes, Duration.ofSeconds(7));
  }

  static final EventType<Void, Void> GadgetStarted = EventType.of("Gadget started", UUID.fromString("3a9e5c1f-7d4b-4e26-8f03-b2d8a4c0e619"));
  static final EventType<Void, Void> GadgetMoved = EventType.of("Gadget moved", UUID.fromString("d6c2a8e4-0b7f-4a91-a5d3-e9f5b1c7a382"));
  static final EventType<Void, Void> GadgetProbed = EventType.of("Gadget probed", UUID.fromString("f1b7d3a9-5e0c-4c48-9a26-c4e0a6d2b915"));
  static final EventType<Void, Void> GadgetAudited = EventType.of("Gadget audited", UUID.fromString("0e4c8a2f-9b6d-4f15-b7e3-a1d5c9f3e270"));

  /// A quick probe, whose outcome is the gadget's next event
  static final Action<Void> Probe = new Action<>() {
    @Override public String name() {return "Probe";}
    @Override public Duration timeout() {return Duration.ofMillis(500);}
    @Override public Mono<InputEvent<?>> execute(Void data, Duration timeLeft) {return Mono.just(new InputEvent<>(GadgetProbed, null));}
    @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(GadgetProbed, null);}
  };

  /// A gadget which isn't stored, which probes and moves itself on at once, so the outcome of the probe comes in the
  /// state it moved to, where it audits with a slow request which isn't stored
  static final EntityType.NotStored Gadget = EntityType.notStored("Gadget", UUID.fromString("b5d1f7a3-8c2e-4e64-a0b9-d3f7c1e5a846"), NotStoredOutboxRequestTest::gadgetTransitions);

  private static Map<State, List<TransitionModel<?, ?>>> gadgetTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(GadgetStarted).to(States.Fetching)
                .assemble(c -> c.log().entityId())
                .trigger(Probe).with(_ -> null)
                .trigger(GadgetMoved).with(_ -> null).on(Gadget).identifiedBy(d -> entityId(d))
                .output()
        ),
        States.Fetching, List.of(onEvent(GadgetMoved).to(States.Shown).output()),
        States.Shown, List.of(
            onEvent(GadgetProbed).toSelf()
                .assembleInput()
                .trigger(AuditProbe.requestDispatched()).with(_ -> HttpRequest.<Void>create(GET, URI.create("http://localhost:1/audit")))
                .on(AuditProbe).identifiedBy(newEntityId())
                .output(),
            onEvent(GadgetAudited).toSelf().output()
        )
    );
  }

  static final AtMostOnce.NotStored<HttpRequest<Void>> AuditProbe = HttpOutbox.atMostOnce()
      .requestPayloadType(DataType.none())
      .responsePayloadType(DataType.none())
      .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
      .inflightTimeout(Duration.ofMinutes(1))
      .processType(Gadget)
      .onNotSent(GadgetAudited)
      .onMissingResponse(GadgetAudited)
      .onInvalidResponseRejection(GadgetAudited)
      .onInvalidResponseUnknown(GadgetAudited)
      .contentParser(_ -> valid(null))
      .onSuccess(GadgetAudited)
      .onFailure(GadgetAudited)
      .isAccepted(r -> r.statusCode() == 200)
      .isRejected(r -> r.statusCode() >= 400)
      .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400)
      .notStored()
      .build("AuditProbe", UUID.fromString("6e2a8c4f-1d7b-4b30-9f56-e8c4a0d6f129"));

  /// The outcome of an action comes in the state an event triggered at once in the meantime moved its entity to
  @Test
  public void aSlowRequestNotStoredDispatchedOnAnOutcomeAfterTheEntityMovedOnIsRefused() {
    var gadgets = HttpInbox.of(List.of(HttpInboxRequest
        .matching(m -> m.requestLine().matches("POST .*/gadgets"))
        .noContent()
        .notStored()
        .process(GadgetStarted, Gadget, newEntity())
        .build("StartGadget", UUID.fromString("4f0b6d2a-8e3c-4a97-b1f5-c7a3e9d5b061"))));
    var machine = Init.stateMachine(UUID.randomUUID().toString(), gadgets.entityTypes());
    assertThatThrownBy(() -> new NettyHttpServer(machine, gadgets, Duration.ofSeconds(5)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("AuditProbe");
  }

  @Test
  public void aListenerWhoseResponseTimeoutIsntLongerThanTheInflightTimeoutIsRefused() {
    assertThatThrownBy(() -> new NettyHttpServer(stateMachine, inbox, Duration.ofMillis(500)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("FetchArticle")
        .hasMessageContaining("response timeout");
  }
}
