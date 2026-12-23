package com.github.thxmasj.backend.http.inbox;

import com.github.thxmasj.backend.http.outbox.HttpOutbox;
import static com.github.thxmasj.backend.core.BuiltinEventTypes.EventsRolledBack;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntitySelector.entityIdFromSession;
import static com.github.thxmasj.backend.core.EntitySelector.newEntityId;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.assemble;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.core.Validated.invalid;
import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.HttpRequest.Method.DELETE;
import static com.github.thxmasj.backend.http.HttpRequest.Method.POST;
import static com.github.thxmasj.backend.http.HttpRequest.Method.PUT;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.FailedRequestCompleted;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.InvalidRequestCompleted;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.Request;
import static com.github.thxmasj.backend.http.inbox.HttpInbox.RequestCompleted;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.parseEntityId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.parseMessageId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.pathEntityId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.pathMessageId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.when;
import static com.github.thxmasj.backend.http.inbox.HttpInboxTest.States.Off;
import static com.github.thxmasj.backend.http.inbox.HttpInboxTest.States.On;
import static com.github.thxmasj.backend.http.inbox.HttpInboxTest.States.Processing;
import static com.github.thxmasj.backend.http.inbox.HttpInboxTest.States.Unreachable;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.github.thxmasj.backend.core.EventType.Rollback.Data;
import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.DelaySpecification;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventTrigger;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Severity;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.TransitionModelBuilder.TransitionContext;
import com.github.thxmasj.backend.core.Tuples.Tuple2;
import com.github.thxmasj.backend.core.Validated.Valid;
import com.github.thxmasj.backend.core.internal.EventTypes;
import com.github.thxmasj.backend.core.test.Init;
import com.github.thxmasj.backend.diagram.StateDiagramFormatter;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpMessageParser;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.Masking;
import com.github.thxmasj.backend.transport.inbox.InboxIndex;
import com.github.thxmasj.backend.transport.inbox.InboxState;
import com.github.thxmasj.backend.transport.inbox.RoutedRequest;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest.Rollback;
import com.github.thxmasj.backend.http.inbox.HttpServer.Listening;
import com.github.thxmasj.backend.transport.outbox.OutboxRequest;
import com.github.thxmasj.backend.http.outbox.NettyHttpClient;
import com.github.thxmasj.backend.http.outbox.NettyHttpClientBuilder;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;

public class HttpInboxTest {

  enum States implements State {
    On,
    Off,
    Processing,
    Unreachable
  }

  private static final Random random = new Random();

  static final EntityType Lamp = EntityType.of("Lamp", UUID.fromString("59d3158c-7b2a-4312-a293-325858c2673f"), HttpInboxTest::lampTransitions);

  private static OutboxRequest<HttpRequest<Void>> Process0Outbox;
  private static OutboxRequest<HttpRequest<Void>> Process3Outbox;

  private static Map<State, List<TransitionModel<?, ?>>> lampTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(InternalProcessingRequested).to(On)
                .assemble(TransitionContext::eventReference)
                .trigger(Process0Outbox.requestDispatched()).with(_ -> requestMessage("/process/0")).on(Process0Outbox).identifiedBy(newEntityId())
                //.trigger(new ProcessRequest(0)).with(_ -> null).to(DeviceListener).guaranteed()
                .trigger(RequestCompleted).with(d -> tuple("Light is on! " + random.nextLong(), d.t1())).on(Request).identifiedBy(entityIdFromSession())
                .output(),
            onEvent(ComplexInternalProcessingRequested).to(Processing)
                .assemble(d -> d)
                .trigger(ComplexInternalProcessingCompleted).on(Lamp).identifiedBy(entityIdFromSession())
                .output(),
            onEvent(ExternalProcessingRequested).to(Processing)
                .assembleInput()
                .trigger(Process0Outbox.requestDispatched()).with(_ -> requestMessage("/process/0")).on(Process0Outbox).identifiedBy(newEntityId())
                .output(),
            onEvent(LongExternalProcessingRequested).to(Processing)
                .assembleInput()
                .trigger(Process3Outbox.requestDispatched()).with(_ -> requestMessage("/process/3000")).on(Process3Outbox).identifiedBy(newEntityId())
                .reversible(
                    assemble((log, rollbackType) -> "")
                        // NB: Response in request/reply session not possible with reversals triggered by the resolver
                        // .trigger(ComplexInternalProcessResponse).with(_ -> "Failed to switch on light!
                        // :(((").on(inboxExchange).identifiedBy(entityIdFromSession())
                        .trigger(Process0Outbox.requestDispatched()).with(_ -> requestMessage("/process/0")).on(Process0Outbox).identifiedBy(newEntityId())
                )
                .output(),
            // Waits for an outbox request which is held until the test releases it, sent with the id of the lamp
            onEvent(HeldExternalProcessingRequested).to(Processing)
                .assemble(TransitionContext::eventReference)
                .trigger(Process3Outbox.requestDispatched()).with(reference -> requestMessage("/held/" + reference.entityId())).on(Process3Outbox).identifiedBy(newEntityId())
                .output(),
            onEvent(SubsystemUnavailableProcessingRequested).to(Unreachable)
                .assemble(TransitionContext::eventReference)
                .trigger(FailedRequestCompleted).with(d -> tuple("Subsystem unavailable", d)).on(Request).identifiedBy(entityIdFromSession())
                .output(),
            onEvent(LampSwitchedOn).to(On).output()
        ),
        On, List.of(
            onEvent(InternalProcessingRequested).to(Off).assembleInput().output(d -> d),
            onEvent(LampSwitchedOff).to(Off).output(),
            onEvent(ProcessingCancelled).toSelf()
                .assemble(c -> tuple(c.input(), c.eventReference()))
                .trigger(RequestCompleted).with(d -> tuple("Cancelled", d.t2())).on(Request).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t1()),
            onEvent(ZeroProcessingRequested).toSelf()
                .assemble(c -> tuple(c.input(), c.eventReference()))
                .trigger(RequestCompleted).with(d -> tuple("Complete", d.t2())).on(Request).identifiedBy(entityIdFromSession())
                .output(d -> d.t1().t1())
        ),
        Off, List.of(
            onEvent(InternalProcessingRequested).to(On)
                .assemble(TransitionContext::eventReference)
                .trigger(Process0Outbox.requestDispatched()).with(_ -> requestMessage("/process/0")).on(Process0Outbox).identifiedBy(newEntityId())
                //.trigger(new ProcessRequest(0)).with(_ -> null).to(DeviceListener).guaranteed()
                .trigger(RequestCompleted).with(d -> tuple("Light is on! " + random.nextLong(), d.t1())).on(Request).identifiedBy(entityIdFromSession())
                .output(),
            onEvent(ComplexInternalProcessingRequested).to(Processing)
                .assemble(d -> d)
                .trigger(ComplexInternalProcessingCompleted).on(Lamp).identifiedBy(entityIdFromSession())
                .output(),
            onEvent(ExternalProcessingRequested).to(Processing)
                .assembleInput()
                .trigger(Process0Outbox.requestDispatched()).with(_ -> requestMessage("/process/0")).on(Process0Outbox).identifiedBy(newEntityId())
                .output(),
            onEvent(LongExternalProcessingRequested).to(Processing)
                .assembleInput()
                .trigger(Process3Outbox.requestDispatched()).with(_ -> requestMessage("/process/3000")).on(Process3Outbox).identifiedBy(newEntityId())
                .reversible(
                    assemble((log, rollbackType) -> "")
                        // NB: Response in request/reply session not possible with reversals triggered by the resolver
                        // .trigger(ComplexInternalProcessResponse).with(_ -> "Failed to switch on light!
                        // :(((").on(inboxExchange).identifiedBy(entityIdFromSession())
                        .trigger(Process0Outbox.requestDispatched()).with(_ -> requestMessage("/process/0")).on(Process0Outbox).identifiedBy(newEntityId())
                )
                .output(),
            onEvent(LampSwitchedOn).to(On).output()
        ),
        Processing, List.of(
            onEvent(EventsRolledBack).toSelf().assembleInput().output(d -> d),
            onEvent(ComplexInternalProcessingCompleted).to(On)
                .assemble(TransitionContext::eventReference)
                .trigger(RequestCompleted).with(d -> tuple("Phew! Light is switched on! " + random.nextLong(), d)).on(Request).identifiedBy(entityIdFromSession())
                .output(),
            onEvent(ExternalProcessingCompleted).to(On)
                .assemble(TransitionContext::eventReference)
                .trigger(RequestCompleted).with(d -> tuple("Light is externally switched on! " + random.nextLong(), d)).on(Request).identifiedBy(entityIdFromSession())
                .output()
        ),
        Unreachable, List.of(
            onEvent(AlwaysRejectedEventSubmitted).toSelf().output()
        )
    );
  }

  record InternalProcess(String a, int b) {}

  record Reversal(String messageId) {}

  public record Zero(String value) {}

  static EventType<Zero, Zero>
      ZeroProcessingRequested = EventType.of(
      "Zero processing requested",
      UUID.fromString("aa70041a-a68f-4bcd-831f-5029eb329a05"),
      DataType.json(Zero.class)
  );
  static EventType<Void, Void>
      AlwaysRejectedEventSubmitted = EventType.of(
      "Always rejected event submitted",
      UUID.fromString("bd98a725-ac60-4db4-b7db-ce08a295ffca")
  ),
      InternalProcessingRequested = EventType.of(
          "Internal processing requested",
          UUID.fromString("5909336e-cc75-4c58-902f-fb68f08b0caa")
      ),
      ComplexInternalProcessingRequested = EventType.of(
          "Complex internal processing requested",
          UUID.fromString("16c1792d-9fb7-4f91-b55b-b59e2b00bad8")
      ),
      ComplexInternalProcessingCompleted = EventType.of(
          "Complex internal processing completed",
          UUID.fromString("88c87c85-7778-4171-bc75-702f9e60b00e")
      ),
      SubsystemUnavailableProcessingRequested = EventType.of(
          "Subsystem unavailable processing requested",
          UUID.fromString("af7756d1-0566-42d8-907b-70443bc7d879")
      );
  static EventType<Void, Void> ExternalProcessingCompleted = EventType.of(
      "External processing completed",
      UUID.fromString("464fca06-f872-4e38-a167-5550f5247310"),
      DataType.none()
  );
  static EventType.Rollback
      ProcessingCancelled = EventType.rollback("Processing cancelled", UUID.fromString("d94c29c8-f113-4dee-921f-1a8e58f916f4"));
  static EventType<Void, Void>
      ExternalProcessingRequested = EventType.of(
      "External processing requested",
      UUID.fromString("12a97e70-58cc-46a8-aed9-f867cfc7375f")
  ),
      LongExternalProcessingRequested = EventType.of(
          "Long external processing requested",
          UUID.fromString("6ebcbbec-5bbc-4c05-96fd-41ad0bbc097a")
      ),
      HeldExternalProcessingRequested = EventType.of(
          "Held external processing requested",
          UUID.fromString("fabe0320-94ab-4925-9fb1-e8d7be3a1ec5")
      );
  static EventType<Void, Void>
      LampSwitchedOn = EventType.of("Lamp switched on", UUID.fromString("5e9a8a9d-6a21-41cf-82dc-857fe1e4c4e0")),
      LampSwitchedOff = EventType.of("Lamp switched off", UUID.fromString("8e1483c8-b649-43b8-b352-5094a94c0dad"));

  /// The key of the issuer of the access tokens, and the key of a client the tokens are bound to by DPoP
  static final com.nimbusds.jose.jwk.RSAKey issuerKey = issuerKey();
  static final com.nimbusds.jose.jwk.ECKey clientKey = TestProofs.ecKey();
  static AccessTokenVerifier verifier = verifier();
  static DPoPProofs proofs = new DPoPProofs(URI.create("https://lamps.example.com"), Clock.systemUTC());

  private static HttpInboxRequest.Builder<byte[]> withBody(String requestLinePattern) {
    return HttpInboxRequest.matching(m -> m.requestLine().matches(requestLinePattern)).contentParser(m -> valid(m.body()));
  }

  /// Can be rolled back by its message id, by rollbacks which may differ in their correlation id when retried
  static HttpInboxRequest<byte[]> InternalRequest = withBody("PUT .*/internal/.*")
      .deduplicateOn(parseMessageId("PUT .*/internal/(.*)", 1))
      .process(InternalProcessingRequested, Lamp, newEntity())
      .rollback(Rollback
          .matching(m -> m.requestLine().matches("DELETE .*/lamps/messages/.*"))
          .noContent()
          .deduplicateOn(parseMessageId("DELETE .*/lamps/messages/(.*)", 1))
          .normalizer(HttpInboxTest::withoutCorrelationId))
      .build("InternalRequest", UUID.fromString("3afa1f14-d4e3-49c4-b6ad-05a733f0b22d"));

  /// One endpoint, whose requests trigger different events by their content, with different inputs and selectors
  static HttpInboxRequest<InternalProcess> ContentRequest = HttpInboxRequest
      .matching(PUT, "/content/{id}")
      .contentParser(HttpInbox.jsonParser(InternalProcess.class, false))
      .deduplicateOn(pathMessageId("id"))
      .process(when("a == internal", p -> p.a().equals("internal")), InternalProcessingRequested, Lamp, newEntity())
      .process(when("a == unavailable", p -> p.a().equals("unavailable")), SubsystemUnavailableProcessingRequested, Lamp, newEntity())
      .process(when("a == zero", p -> p.a().equals("zero")), ZeroProcessingRequested, Lamp, r -> new Zero(r.body().a()), pathEntityId("id"))
      .build("ContentRequest", UUID.fromString("a3c94e1d-5f27-4b80-9d6e-1b8f2c7a4e53"));

  /// Authorized by its body, which a rollback doesn't have, so the rollback has an authorizer of its own
  static HttpInboxRequest<InternalProcess> OwnedRequest = HttpInboxRequest
      .matching(PUT, "/owned/{messageId}")
      .contentParser(HttpInbox.jsonParser(InternalProcess.class, false))
      .deduplicateOn(pathMessageId("messageId"))
      .authorizer((_, body) -> Authorizations.authorized(body.a()))
      .process(InternalProcessingRequested, Lamp, newEntity())
      .rollback(Rollback
          .matching(DELETE, "/owned/messages/{messageId}")
          .noContent()
          .deduplicateOn(pathMessageId("messageId"))
          .authorizer((m, _) -> Authorizations.authorizedElse(m.headerValue("X-Owner"), "Owner missing")))
      .build("OwnedRequest", UUID.fromString("e2b7d14c-6a93-4f08-8c5e-3d9a1f6b2c47"));

  /// Rolled back by a rollback with the message id of the request in its content
  static HttpInboxRequest<byte[]> ReversibleRequest = withBody("PUT .*/reversible/.*")
      .deduplicateOn(parseMessageId("PUT .*/reversible/(.*)", 1))
      .process(InternalProcessingRequested, Lamp, newEntity())
      .rollback(Rollback
          .matching(m -> m.requestLine().matches("POST .*/reversals"))
          .contentParser(HttpInbox.jsonParser(Reversal.class, false))
          .deduplicateOn((_, reversal) -> reversal.messageId() != null ? valid(reversal.messageId()) : invalid("messageId missing")))
      .build("ReversibleRequest", UUID.fromString("9d4e2f7a-1c58-4b36-8e0d-5a7c3f1b9e62"));

  /// Its normalizer expects a header, which a retried request may lack
  static HttpInboxRequest<byte[]> NormalizedRequest = withBody("PUT .*/normalized/.*")
      .deduplicateOn(parseMessageId("PUT .*/normalized/(.*)", 1))
      .normalizer(m -> {
        if (m.headerValue("X-Version") == null)
          throw new IllegalStateException("X-Version missing");
        return m;
      })
      .process(InternalProcessingRequested, Lamp, newEntity())
      .build("NormalizedRequest", UUID.fromString("5c2e8b17-4d9a-4f36-b0e1-7a3d6c9f2e58"));

  /// Masks a query parameter besides the credentials every inbox request masks
  static HttpInboxRequest<byte[]> MaskedRequest = withBody("PUT .*/masked/.*")
      .masking(Masking.queryParameters("code"))
      .process(InternalProcessingRequested, Lamp, newEntity())
      .build("MaskedRequest", UUID.fromString("c1a7e3f9-5b2d-4c80-9e46-a8d2f0b4c613"));

  /// Neither the request nor its routing is stored, while the lamp it switches on is
  static HttpInboxRequest<byte[]> NotStoredRequest = withBody("PUT .*/not-stored/.*")
      .notStored()
      .process(InternalProcessingRequested, Lamp, newEntity())
      .build("NotStoredRequest", UUID.fromString("7f3b9d1e-2c6a-4e85-b0d7-e4a8c2f6b519"));

  /// Masks the body of its response
  static HttpInboxRequest<byte[]> BodyMaskedRequest = withBody("PUT .*/body-masked/.*")
      .masking(Masking.responseBody())
      .process(InternalProcessingRequested, Lamp, newEntity())
      .build("BodyMaskedRequest", UUID.fromString("3e9a5c1f-7b2d-4e64-a8f0-c6d2b4e8a135"));

  /// Not stored, and answered by the callback of an outbox request, in a later transaction of the session
  static HttpInboxRequest<byte[]> NotStoredExternalRequest = withBody("PUT .*/not-stored-external/.*")
      .notStored()
      .process(ExternalProcessingRequested, Lamp, _ -> null, newEntity())
      .build("NotStoredExternalRequest", UUID.fromString("5d1f7b3a-9c2e-4d68-a0b4-e6c8a2f4b971"));

  static List<HttpInboxRequest<?>> requests = List.of(
      ContentRequest,
      NotStoredExternalRequest,
      MaskedRequest,
      BodyMaskedRequest,
      NotStoredRequest,
      NormalizedRequest,
      OwnedRequest,
      ReversibleRequest,
      withBody("PUT .*/protected/.*")
          .authorizer(HttpInbox.bearerToken(verifier, "payments"))
          .process(InternalProcessingRequested, Lamp, newEntity())
          .build("ProtectedRequest", UUID.fromString("0b6f3c1e-8a4d-4f27-9c5e-2d7a1b3e6f84")),
      withBody("PUT .*/dpop-protected/.*")
          .authorizer(HttpInbox.dpopToken(verifier, proofs, "payments"))
          .process(InternalProcessingRequested, Lamp, newEntity())
          .build("DPoPProtectedRequest", UUID.fromString("9c4e2a7b-1d5f-4e83-b6a0-3f8d7c2e5b91")),
      withBody("PUT .*/zero/.*")
          .process(ZeroProcessingRequested, Lamp, _ -> new Zero("Hey!"), parseEntityId("PUT .*/zero/(.*)", 1))
          .build("ZeroRequest", UUID.fromString("7e2c5175-a65d-4795-a285-b0d75e704f5a")),
      InternalRequest,
      withBody("PUT .*/other-internal/.*")
          .process(InternalProcessingRequested, Lamp, newEntity())
          .build("OtherInternalRequest", UUID.fromString("6d1f4a92-3b7e-4c05-8e29-a4f6b1d7c3e8")),
      withBody("PUT .*/handledunknown/.*")
          .process(InternalProcessingRequested, Lamp, (_, _) -> valid(entityId(UUID.randomUUID()))) // Unknown id
          .build("HandledUnknownRequest", UUID.fromString("b411fd45-6c87-43aa-a511-df930d654ec7")),
      withBody("PUT .*/handledreject/.*")
          .process(AlwaysRejectedEventSubmitted, Lamp, newEntity())
          .build("HandledRejectRequest", UUID.fromString("00f910e2-8c22-4403-835d-15e112ac3080")),
      withBody("PUT .*/unavailable/.*")
          .deduplicateOn(parseMessageId("PUT .*/unavailable/(.*)", 1))
          .process(SubsystemUnavailableProcessingRequested, Lamp, newEntity())
          .build("UnavailableRequest", UUID.fromString("29d91ea2-3011-47d5-8e68-51e593a5fe3d")),
      withBody("PUT .*/complexinternal/.*")
          .deduplicateOn(parseMessageId("PUT .*/complexinternal/(.*)", 1))
          .process(ComplexInternalProcessingRequested, Lamp, newEntity())
          .build("ComplexInternalRequest", UUID.fromString("84164954-ad85-4b44-9de6-079bf4805df7")),
      withBody("PUT .*/external/.*")
          .deduplicateOn(parseMessageId("PUT .*/external/(.*)", 1))
          .process(ExternalProcessingRequested, Lamp, _ -> null, newEntity())
          .build("ExternalRequest", UUID.fromString("415cfd95-6feb-4106-8d47-fcf41ddcb3d1")),
      withBody("PUT .*/long-external/.*")
          .process(LongExternalProcessingRequested, Lamp, _ -> null, newEntity())
          .build("LongExternalRequest", UUID.fromString("721fedb2-e715-4c4d-a8fb-e2cdb16f86e5")),
      withBody("PUT .*/held-external/.*")
          .process(HeldExternalProcessingRequested, Lamp, _ -> null, newEntity())
          .build("HeldExternalRequest", UUID.fromString("f6a9ff50-4a6f-44bc-9f8b-f6a7f7bf9070")),
      withBody("PUT .*/rejected/.*")
          .deduplicateOn(parseMessageId("PUT .*/rejected/(.*)", 1))
          .process(AlwaysRejectedEventSubmitted, Lamp, newEntity())
          .build("RejectedRequest", UUID.fromString("e58f3910-0b01-4f8b-bbf3-c7fde4980197")),
      HttpInboxRequest.matching(m -> m.requestLine().matches("DELETE .*/internal/.*"))
          .noContent()
          .process(EventsRolledBack, Lamp, _ -> new Data(0, "Cancel"), parseEntityId("DELETE .*/internal/(.*)", 1))
          .build("CancelRequest", UUID.fromString("f5ef4720-c6bc-4686-be8b-85eeb0fdc372"))
  );

  /// A state machine of the inbox, which also runs the lamps the requests trigger events on, and the outbox requests
  /// the lamps send, with their rollback outboxes
  private static StateMachine createStateMachine(List<HttpInboxRequest<?>> requests) {
    inbox = HttpInbox.of(requests);
    return Init.stateMachine(schema, inbox.entityTypes());
  }

  private static HttpRequest<Void> requestMessage(String path) {
    return HttpRequest.create(
        POST,
        URI.create("http://localhost:" + server.getAddress().getPort() + path)
    );
  }


  private static final String schema = UUID.randomUUID().toString();
  /// The outbox request sent to `/held/<lamp id>`: the id of its lamp, told when it arrives, and its release, until
  /// which it isn't answered
  private record Held(CompletableFuture<UUID> lampId, CompletableFuture<Void> released) {}
  private static final AtomicReference<Held> held = new AtomicReference<>();
  private static HttpInbox inbox;
  private static StateMachine stateMachine;
  private static HttpServer server;

  @BeforeAll
  public static void setUp() throws IOException {
    server = Init.httpServer();
    Init.addDelayContext(server, "/long-process", Duration.ofSeconds(10));
    // Answered once released, from another thread, so that the server's one thread goes on with other requests
    server.createContext("/held/", exchange -> {
      Held request = held.get();
      request.lampId().complete(UUID.fromString(exchange.getRequestURI().getPath().substring("/held/".length())));
      request.released().orTimeout(30, TimeUnit.SECONDS).exceptionally(_ -> null).thenRunAsync(() -> {
        try {
          exchange.sendResponseHeaders(200, 0);
          exchange.getResponseBody().close();
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        } finally {
          exchange.close();
        }
      });
    });
    Init.addDelayContext(server, "/process", uri -> Duration.ofMillis(Long.parseLong(uri.getPath().substring("/process/".length()))));
    Process0Outbox = HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.none())
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .inflightTimeout(Duration.ofSeconds(10))
        .processType(Lamp)
        .onNotSent(ExternalProcessingCompleted)
        .onMissingResponse(ExternalProcessingCompleted)
        .onInvalidResponseRejection(ExternalProcessingCompleted)
        .onInvalidResponseUnknown(ExternalProcessingCompleted)
        .contentParser(message -> message.body() == null ? valid(null) : invalid("Expected empty body"))
        .onSuccess(ExternalProcessingCompleted)
        .onFailure(ExternalProcessingCompleted)
        .isAccepted(r -> r.statusCode() >= 200 && r.statusCode() <= 299)
        .isRejected(r -> r.statusCode() >= 400 && r.statusCode() <= 499)
        .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
        .rollbackOnAcceptedOutbox(HttpOutbox.atLeastOnce()
            .requestPayloadType(DataType.none())
            .responsePayloadType(DataType.none())
            .repeatMessageCreator((_, o) -> o)
            .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
            .inflightTimeout(Duration.ofSeconds(10))
            .contentParser(_ -> valid(null))
            .isAccepted(r -> r.statusCode() >= 200 && r.statusCode() <= 299)
            .isFailureTransient(r -> r.statusCode() >= 500 && r.statusCode() <= 599)
            .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
            .isFailureByInvalidResponseTransient(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
            .isAttemptAvailable(c -> Duration.between(c.enqueueTime(), c.now()).compareTo(Duration.ofHours(5)) < 0)
            .backoffAlgorithm(c -> new DelaySpecification(Duration.ofSeconds(10), Duration.ofMinutes(10), Duration.ofHours(5), 1.5).calculateDelay(c.attemptNumber()))
            .build("Process0RollbackOutbox", UUID.fromString("513f7e3e-c03e-4016-b5f3-ddb981cb1ffe"))
        )
        .build("Process0Outbox", UUID.fromString("2c68ffa2-0935-46fd-a032-2647ca51b801"));
    Process3Outbox = HttpOutbox.atLeastOnce()
        .requestPayloadType(DataType.none())
        .responsePayloadType(DataType.none())
        .repeatMessageCreator((_, requestMessage) -> requestMessage)
        .forwarder(new NettyHttpClient(new NettyHttpClientBuilder().build()))
        .inflightTimeout(Duration.ofSeconds(10))
        .processType(Lamp)
        .contentParser(_ -> valid(null))
        .onSuccess(ExternalProcessingCompleted)
        .isAccepted(r -> r.statusCode() >= 200 && r.statusCode() <= 299)
        .isFailureTransient(r -> r.statusCode() >= 500 && r.statusCode() <= 599)
        .isRejectedByInvalidResponse(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
        .isFailureByInvalidResponseTransient(r -> r.t1().statusCode() >= 400 && r.t1().statusCode() <= 499)
        .isAttemptAvailable(c -> Duration.between(c.enqueueTime(), c.now()).compareTo(Duration.ofHours(5)) < 0)
        .backoffAlgorithm(c -> new DelaySpecification(Duration.ofSeconds(10), Duration.ofMinutes(10), Duration.ofHours(5), 1.5).calculateDelay(c.attemptNumber()))
        .build("Process3Outbox", UUID.fromString("2e86f07c-50ed-4922-9839-54dca94be4b6"));
    stateMachine = createStateMachine(requests);
  }

  @Test
  public void whenInternalProcessRequestThenInternalProcessResponse() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> responseEvent = onRequest(
        PUT,
        URI.create("/internal/" + messageId),
        new ObjectMapper().writeValueAsBytes(new InternalProcess("Hello", 1))
    );
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(201, response.statusCode());
    assertTrue(ProblemDetail.parse(response.body()).detail().startsWith("Light is on!"));
  }

  @Test
  public void whenRequestAcceptedThenRequestIsIndexedByEntityOfProcess() throws IOException {
    onRequest(
        PUT,
        URI.create("/internal/" + UUID.randomUUID()),
        new ObjectMapper().writeValueAsBytes(new InternalProcess("Hello", 1))
    );
    // The index events of the requests accepted in this test class, by the entity id of the request
    Map<UUID, UUID> processIds = Init.client().sql(
            "SELECT EntityId, Data FROM \"" + schema + "\".\"IndexEvent\" WHERE Type=:type"
        )
        .name("Test.ProcessReferenced")
        .bind("type", InboxIndex.ProcessReferenced.id())
        .map(row -> Map.entry(row.get("EntityId", UUID.class), DataType.uuid().unmarshal(row.get("Data", byte[].class))))
        .all()
        .collectMap(Map.Entry::getKey, Map.Entry::getValue)
        .block();
    assertNotNull(processIds);
    assertFalse(processIds.isEmpty());
    var requestEntityTypeIds = requests.stream().map(EntityType::id).toList();
    processIds.forEach((requestId, processId) -> {
      assertTrue(requestEntityTypeIds.contains(entityTypeId(requestId)), "The index entity is that of an inbox request");
      assertEquals(Lamp.id(), entityTypeId(processId), "The index key is the entity the request was processed on");
    });
  }

  /// The data of the stored events of the type on the entities of the entity type, as text
  private static List<String> storedData(EntityType entityType, EventType<?, ?> type) {
    return Init.client().sql(
            "SELECT e.Data FROM \"" + schema + "\".\"Event\" e JOIN \"" + schema + "\".\"Entity\" n ON n.EntityId=e.EntityId" +
                " WHERE n.EntityTypeId=:entityType AND e.Type=:type"
        )
        .name("Test.StoredData")
        .bind("entityType", entityType.id())
        .bind("type", type.id())
        .map(row -> new String(row.get("Data", byte[].class)))
        .all()
        .collectList()
        .block();
  }

  private HttpRequest<byte[]> maskedRequest(String messageId, String code, String token) {
    return new HttpRequest<>(
        PUT,
        URI.create("/masked/" + messageId + "?code=" + code + "&state=s1"),
        Headers.of("Authorization", "Bearer " + token, "Cookie", "session=" + token, "X-Other", "kept"),
        asJson(new InternalProcess("Hello", 1))
    );
  }

  @Test
  public void whenRequestIsStoredThenCredentialsAndMaskedParametersAreMasked() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> response = onRequest(inbox.trigger(), maskedRequest(messageId, "c0de", "t0ken"));
    assertEquals(201, HttpResponse.raw(response.getUnmarshalledData()).statusCode());

    String stored = storedData(MaskedRequest, HttpInbox.RequestAccepted).stream().filter(d -> d.contains(messageId)).findFirst().orElseThrow();
    assertThat(stored)
        .contains("/masked/" + messageId + "?code=***&state=s1", "Authorization:***", "Cookie:***", "X-Other:kept")
        .doesNotContain("c0de", "t0ken");
    // The routing is of the session only: the inbox request stores the request
    assertEquals(null, entityTypeId(response.entityId()), "The routing is not stored");
  }

  @Test
  public void whenRequestMasksTheBodyOfItsResponseThenItIsStoredMasked() {
    Event<?> response = onRequest(PUT, URI.create("/body-masked/" + UUID.randomUUID()), asJson(new InternalProcess("Hello", 1)));
    assertTrue(new String(HttpResponse.raw(response.getUnmarshalledData()).body()).contains("Light is on!"));
    assertThat(storedData(BodyMaskedRequest, HttpInbox.RequestCompleted)).isNotEmpty()
        .allSatisfy(data -> assertThat(data).doesNotContain("Light is on!").contains("***"));
  }

  @Test
  public void requestMaskingTheBodyOfItsResponseCantBeDeduplicated() {
    assertThatThrownBy(() -> withBody("PUT .*/x/.*")
        .deduplicateOn(parseMessageId("PUT .*/x/(.*)", 1))
        .masking(Masking.responseBody())
        .process(InternalProcessingRequested, Lamp, newEntity())
        .build("X", UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("masks the body of its response, so it can't be deduplicated");
  }

  /// The first response sets a cookie, which is masked in the event log, so a retry can't be given it
  @Test
  public void whenRetryOfARequestWhoseResponseIsMaskedThenConflict() {
    var bell = bell(false);
    var request = HttpInboxRequest.matching(m -> m.requestLine().matches("PUT /bell/.*")).noContent()
        .deduplicateOn(parseMessageId("PUT /bell/(.*)", 1))
        .process(BellRung, bell, newEntity())
        .response(Rang, _ -> new HttpResponse<>(200, "OK", Headers.of("Set-Cookie", "session=s3cret"), null))
        .build("CookieRequest", UUID.fromString("9b1d7f3a-5c2e-4a86-b4d0-e8f6a2c4b917"));
    var cookieInbox = HttpInbox.of(List.of(request));
    var machine = Init.stateMachine(UUID.randomUUID().toString(), cookieInbox.entityTypes());
    var message = new HttpRequest<byte[]>(PUT, URI.create("/bell/" + UUID.randomUUID()), Headers.of(), null);
    Function<HttpRequest<byte[]>, HttpResponse<byte[]>> send = m -> HttpResponse.raw(machine.onEvent(cookieInbox.trigger(), m)
        .skip(1).next().block(Duration.ofSeconds(5)).getUnmarshalledData());

    HttpResponse<byte[]> first = send.apply(message);
    assertEquals(200, first.statusCode());
    assertEquals("session=s3cret", first.headerValue("Set-Cookie"));
    HttpResponse<byte[]> retry = send.apply(message);
    assertEquals(409, retry.statusCode());
    assertEquals(null, retry.headerValue("Set-Cookie"));
  }

  @Test
  public void whenRetryDiffersOnlyInItsCredentialsThenItGetsTheFirstResponse() throws IOException {
    String messageId = UUID.randomUUID().toString();
    HttpResponse<byte[]> first = HttpResponse.raw(onRequest(inbox.trigger(), internalRequest(messageId, "t0ken")).getUnmarshalledData());
    HttpResponse<byte[]> retry = HttpResponse.raw(onRequest(inbox.trigger(), internalRequest(messageId, "refreshed")).getUnmarshalledData());
    assertEquals(201, retry.statusCode());
    assertArrayEquals(first.body(), retry.body());
  }

  private HttpRequest<byte[]> internalRequest(String messageId, String token) {
    return new HttpRequest<>(
        PUT,
        URI.create("/internal/" + messageId),
        Headers.of("Authorization", "Bearer " + token, "Cookie", "session=" + token),
        asJson(new InternalProcess("Hello", 1))
    );
  }

  @Test
  public void requestMaskingMoreThanCredentialsCantBeDeduplicated() {
    assertThatThrownBy(() -> withBody("PUT .*/x/.*")
        .deduplicateOn(parseMessageId("PUT .*/x/(.*)", 1))
        .masking(Masking.queryParameters("code"))
        .process(InternalProcessingRequested, Lamp, newEntity())
        .build("X", UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("masks more of its requests than their credentials, so it can't be deduplicated");
  }

  @Test
  public void whenRequestIsNotStoredThenNothingOfItIs() {
    Event<?> response = onRequest(PUT, URI.create("/not-stored/" + UUID.randomUUID()), asJson(new InternalProcess("Hello", 1)));
    HttpResponse<byte[]> message = HttpResponse.raw(response.getUnmarshalledData());
    assertEquals(201, message.statusCode());
    assertTrue(new String(message.body()).contains("Light is on!"));
    assertThat(storedData(NotStoredRequest, HttpInbox.RequestCompleted)).isEmpty();
  }

  /// The request is of the session only, which the callback of the outbox request is a later transaction of
  @Test
  public void whenRequestIsNotStoredThenItIsAnsweredInALaterTransactionOfTheSessionToo() {
    Event<?> response = onRequest(PUT, URI.create("/not-stored-external/" + UUID.randomUUID()), "Hello!".getBytes());
    HttpResponse<byte[]> message = HttpResponse.raw(response.getUnmarshalledData());
    assertEquals(201, message.statusCode());
    assertTrue(new String(message.body()).contains("Light is externally switched on!"));
    assertThat(storedData(NotStoredExternalRequest, HttpInbox.RequestCompleted)).isEmpty();
  }

  /// A request which is not stored can't be deduplicated nor rolled back, as a retry or a rollback is recognised by the
  /// request stored, so its builder has no step for it, nor has the builder of one which is deduplicated a step making
  /// it not stored. The request built is of an entity type which is not stored.
  @Test
  public void notStoredRequestCantBeDeduplicated() {
    assertThat(methodNames(HttpInboxRequest.NotStoredBuilder.class)).doesNotContain("deduplicateOn", "rollback", "notStored");
    assertThat(methodNames(HttpInboxRequest.DeduplicatedBuilder.class)).doesNotContain("notStored");
    EntityType.NotStored request = withBody("PUT .*/x/.*")
        .notStored()
        .process(InternalProcessingRequested, Lamp, newEntity())
        .build("X", UUID.randomUUID());
    assertEquals("X", request.name());
  }

  private static List<String> methodNames(Class<?> type) {
    return java.util.Arrays.stream(type.getMethods()).map(java.lang.reflect.Method::getName).toList();
  }

  private static UUID entityTypeId(UUID entityId) {
    return Init.client().sql("SELECT EntityTypeId FROM \"" + schema + "\".\"Entity\" WHERE EntityId=:entityId")
        .name("Test.EntityType")
        .bind("entityId", entityId)
        .map(row -> row.get("EntityTypeId", UUID.class))
        .one()
        .block();
  }

  @Test
  public void whenInternalProcessRequestOverHttpThenInternalProcessResponse() throws IOException {
    Listening listener = new NettyHttpServer(stateMachine, inbox).listen(0);
    try {
      HttpResponse<byte[]> response = new NettyHttpClient(new NettyHttpClientBuilder().build())
          .exchange(new HttpRequest<>(
              PUT,
              URI.create("http://localhost:" + listener.port() + "/internal/" + UUID.randomUUID()),
              Headers.of(),
              new ObjectMapper().writeValueAsBytes(new InternalProcess("Hello", 1))
          ), Duration.ofSeconds(5))
          .block(Duration.ofSeconds(5));
      assertEquals(201, response.statusCode());
      assertTrue(ProblemDetail.parse(response.body()).detail().startsWith("Light is on!"));
    } finally {
      listener.close();
    }
  }

  @Test
  public void whenCorrelationIdHeaderOverHttpThenResponseHasSameCorrelationId() throws IOException {
    HttpResponse<byte[]> response = exchangeOverHttp(new NettyHttpServer(stateMachine, inbox), Headers.of("X-Correlation-Id", "abc-123"));
    assertEquals("abc-123", response.headerValue("X-Correlation-Id"));
  }

  @Test
  public void whenCustomCorrelationIdHeaderOverHttpThenResponseHasSameCorrelationId() throws IOException {
    HttpResponse<byte[]> response = exchangeOverHttp(
        new NettyHttpServer(stateMachine, inbox.correlationIdHeader("CorrelationId")),
        Headers.of("CorrelationId", "correlation-123", "X-Correlation-Id", "ignored")
    );
    assertEquals("correlation-123", response.headerValue("X-Correlation-Id"));
  }

  @Test
  public void whenCorrelationIdHeaderWithoutListenerThenResponseHasSameCorrelationId() {
    var request = internalRequest(UUID.randomUUID().toString(), "t0ken");
    var withHeader = new HttpRequest<>(request.method(), request.uri(), request.headers().plus("CorrelationId", "correlation-456"), request.body());
    HttpResponse<byte[]> response = HttpResponse.raw(
        stateMachine.onEvent(inbox.correlationIdHeader("CorrelationId").trigger(), withHeader)
            .skip(1)
            .next()
            .block(Duration.ofSeconds(5))
            .getUnmarshalledData()
    );
    assertEquals("correlation-456", response.headerValue("X-Correlation-Id"));
  }

  @Test
  public void whenNoCorrelationIdHeaderWithoutListenerThenGeneratedCorrelationId() {
    HttpResponse<byte[]> response = HttpResponse.raw(
        stateMachine.onEvent(inbox.trigger(), internalRequest(UUID.randomUUID().toString(), "t0ken"))
            .skip(1)
            .next()
            .block(Duration.ofSeconds(5))
            .getUnmarshalledData()
    );
    assertThat(response.headerValue("X-Correlation-Id")).matches("SYS-\\d{19}");
  }

  @Test
  public void whenNoCorrelationIdHeaderOverHttpThenGeneratedCorrelationId() throws IOException {
    HttpResponse<byte[]> response = exchangeOverHttp(new NettyHttpServer(stateMachine, inbox), Headers.of());
    assertThat(response.headerValue("X-Correlation-Id")).matches("SYS-\\d{19}");
  }

  /// A request with an invalid header is rejected as a bad request rather than repaired (RFC 9110 section 5.5), here a
  /// NUL in a value, which an HTTP client won't send, so the request is written to the socket
  @Test
  public void whenHeaderValueInvalidOverHttpThenBadRequest() throws IOException {
    Listening listener = new NettyHttpServer(stateMachine, inbox).listen(0);
    try (var socket = new Socket("localhost", listener.port())) {
      socket.setSoTimeout(5000);
      socket.getOutputStream().write("GET /internal/1 HTTP/1.1\r\nHost: localhost\r\nX-Foo: a\0b\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1)).readLine();
      assertThat(statusLine).startsWith("HTTP/1.1 400");
    } finally {
      listener.close();
    }
  }

  /// A request with a method the server doesn't know is answered with 501 Not Implemented (RFC 9110 section 15.6.2)
  @Test
  public void whenMethodUnknownOverHttpThenNotImplemented() throws IOException {
    Listening listener = new NettyHttpServer(stateMachine, inbox).listen(0);
    try (var socket = new Socket("localhost", listener.port())) {
      socket.setSoTimeout(5000);
      socket.getOutputStream().write("PROPFIND /internal/1 HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1)).readLine();
      assertThat(statusLine).startsWith("HTTP/1.1 501");
    } finally {
      listener.close();
    }
  }

  /// A filter giving no response, neither by itself nor from the inbox, fails the request with 500 Internal Server
  /// Error, rather than leaving the server to answer with a default
  @Test
  public void whenFilterGivesNoResponseOverHttpThenInternalServerError() {
    Listening listener = new NettyHttpServer(stateMachine, inbox).filter((_, _) -> Mono.empty()).listen(0);
    try {
      HttpResponse<byte[]> response = new NettyHttpClient(new NettyHttpClientBuilder().build())
          .exchange(new HttpRequest<>(
              PUT,
              URI.create("http://localhost:" + listener.port() + "/internal/" + UUID.randomUUID()),
              Headers.of(),
              "{}".getBytes()
          ), Duration.ofSeconds(5))
          .block(Duration.ofSeconds(5));
      assertEquals(500, response.statusCode());
    } finally {
      listener.close();
    }
  }

  @Test
  public void nullFilterIsRejected() {
    assertThatThrownBy(() -> new NettyHttpServer(stateMachine, inbox).filter(null))
        .isInstanceOf(NullPointerException.class);
  }

  /// Closing the server lets a request being answered finish, within the time given, so that a client isn't cut off
  /// when e.g. the application is stopped, and the server is awaited closed only once it has
  @Test
  public void whenClosedWhileRequestIsAnsweredThenRequestIsAnswered() throws Exception {
    var received = new CompletableFuture<Long>();
    Listening listener = new NettyHttpServer(stateMachine, inbox)
        .filter((_, _) -> {
          received.complete(System.nanoTime());
          return Mono.delay(Duration.ofMillis(500)).thenReturn(new HttpResponse<>(200, "OK"));
        })
        .listen(0);
    try (var socket = new Socket("localhost", listener.port())) {
      socket.setSoTimeout(5000);
      var awaited = CompletableFuture.supplyAsync(() -> {
        listener.awaitClosed();
        return System.nanoTime();
      });
      socket.getOutputStream().write("GET /internal/1 HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      long answering = received.get(5, TimeUnit.SECONDS);
      listener.close(Duration.ofSeconds(5));
      long closed = System.nanoTime();
      String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1)).readLine();
      assertThat(statusLine).startsWith("HTTP/1.1 200");
      // Close and awaitClosed returned only once the request was answered, half a second after it was received, and
      // close didn't wait for the time given to pass
      assertThat(Duration.ofNanos(closed - answering)).isBetween(Duration.ofMillis(500), Duration.ofSeconds(4));
      assertThat(Duration.ofNanos(awaited.get(5, TimeUnit.SECONDS) - answering)).isGreaterThanOrEqualTo(Duration.ofMillis(500));
    } finally {
      listener.close();
    }
  }

  /// Closing a server whose request isn't answered within the time given returns when the time has passed, rather than
  /// failing, so that e.g. a shutdown hook goes on to close the state machine, and the connection of the request is
  /// closed rather than kept open
  @Test
  public void whenClosedWhileRequestIsNotAnsweredInTimeThenCloseReturnsAndConnectionIsClosed() throws Exception {
    var received = new CompletableFuture<Void>();
    Listening listener = new NettyHttpServer(stateMachine, inbox)
        .filter((_, _) -> {
          received.complete(null);
          return Mono.never();
        })
        .listen(0);
    try (var socket = new Socket("localhost", listener.port())) {
      socket.setSoTimeout(5000);
      socket.getOutputStream().write("GET /internal/1 HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      received.get(5, TimeUnit.SECONDS);
      long start = System.nanoTime();
      listener.close(Duration.ofMillis(500));
      Duration took = Duration.ofNanos(System.nanoTime() - start);
      // It waited for the request until the time had passed
      assertThat(took).isGreaterThanOrEqualTo(Duration.ofMillis(500));
      assertEquals(-1, socket.getInputStream().read());
    } finally {
      listener.close();
    }
  }

  /// Closing the server on a thread which mustn't block fails, rather than cutting off the requests being answered at
  /// once, and the server goes on listening
  @Test
  public void whenClosedOnNonBlockingThreadThenFailsAndServerGoesOnListening() throws IOException {
    Listening listener = new NettyHttpServer(stateMachine, inbox).listen(0);
    try {
      assertThatThrownBy(() -> Mono.fromRunnable(listener::close).subscribeOn(Schedulers.parallel()).block())
          .isInstanceOf(IllegalStateException.class);
      new Socket("localhost", listener.port()).close();
    } finally {
      listener.close();
    }
  }

  /// A header received several times is kept as several, in order, rather than joined, and every value of a header of
  /// the response is sent, e.g. two cookies set, which can't be joined in one header
  @Test
  public void whenHeaderRepeatedOverHttpThenValuesKeptApart() throws IOException {
    var received = new AtomicReference<HttpRequest<byte[]>>();
    Listening listener = new NettyHttpServer(stateMachine, inbox)
        .filter((request, next) -> {
          received.set(request);
          return next.apply(request).map(response -> new HttpResponse<>(
              response.statusCode(),
              response.reasonPhrase(),
              response.headers().plus("Set-Cookie", "a=1").plus("Set-Cookie", "b=2"),
              response.body()
          ));
        })
        .listen(0);
    try {
      HttpResponse<byte[]> response = new NettyHttpClient(new NettyHttpClientBuilder().build())
          .exchange(new HttpRequest<>(
              PUT,
              URI.create("http://localhost:" + listener.port() + "/internal/" + UUID.randomUUID()),
              Headers.builder().add("X-Tag", "a, b").add("X-Other", "c").add("x-tag", "d").build(),
              new ObjectMapper().writeValueAsBytes(new InternalProcess("Hello", 1))
          ), Duration.ofSeconds(5))
          .block(Duration.ofSeconds(5));
      assertEquals(201, response.statusCode());
      assertEquals(List.of("a, b", "d"), received.get().headerValues("X-Tag"));
      assertEquals(List.of("a=1", "b=2"), response.headerValues("Set-Cookie"));
    } finally {
      listener.close();
    }
  }

  private HttpResponse<byte[]> exchangeOverHttp(NettyHttpServer inboxServer, Headers headers) throws IOException {
    Listening listener = inboxServer.listen(0);
    try {
      HttpResponse<byte[]> response = new NettyHttpClient(new NettyHttpClientBuilder().build())
          .exchange(new HttpRequest<>(
              PUT,
              URI.create("http://localhost:" + listener.port() + "/internal/" + UUID.randomUUID()),
              headers,
              new ObjectMapper().writeValueAsBytes(new InternalProcess("Hello", 1))
          ), Duration.ofSeconds(5))
          .block(Duration.ofSeconds(5));
      assertEquals(201, response.statusCode());
      return response;
    } finally {
      listener.close();
    }
  }

  /// A function of the inbox request which throws, here the normalizer comparing a retried request with the first one,
  /// fails the transition, and the request is answered with 500 Internal Server Error
  @Test
  public void whenNormalizerThrowsOnRetriedRequestOverHttpThenInternalServerError() {
    Listening listener = new NettyHttpServer(stateMachine, inbox).listen(0);
    try {
      var client = new NettyHttpClient(new NettyHttpClientBuilder().build());
      URI uri = URI.create("http://localhost:" + listener.port() + "/normalized/" + UUID.randomUUID());
      var versioned = new HttpRequest<>(PUT, uri, Headers.of("X-Version", "1"), "Hello!".getBytes());
      HttpResponse<byte[]> first = client.exchange(versioned, Duration.ofSeconds(5))
          .block(Duration.ofSeconds(5));
      assertEquals(201, first.statusCode());
      HttpResponse<byte[]> retried = client
          .exchange(new HttpRequest<>(PUT, uri, Headers.of(), "Hello!".getBytes()), Duration.ofSeconds(5))
          .block(Duration.ofSeconds(5));
      assertEquals(500, retried.statusCode());
    } finally {
      listener.close();
    }
  }

  @Test
  public void whenFilterRewritesRequestOverHttpThenRewrittenRequestIsRouted() throws IOException {
    Listening listener = new NettyHttpServer(stateMachine, inbox)
        .filter((request, next) -> next.apply(new HttpRequest<>(
            PUT,
            URI.create(request.uri().getPath().replace("/rewritten/", "/internal/")),
            request.headers(),
            request.body()
        )))
        .listen(0);
    try {
      HttpResponse<byte[]> response = new NettyHttpClient(new NettyHttpClientBuilder().build())
          .exchange(new HttpRequest<>(
              PUT,
              URI.create("http://localhost:" + listener.port() + "/rewritten/" + UUID.randomUUID()),
              Headers.of(),
              new ObjectMapper().writeValueAsBytes(new InternalProcess("Hello", 1))
          ), Duration.ofSeconds(5))
          .block(Duration.ofSeconds(5));
      assertEquals(201, response.statusCode());
    } finally {
      listener.close();
    }
  }

  /// A request whose event the state of its lamp rejects while the outbox request the lamp sent is pending is tried
  /// again only until a second before the response timeout, counted from when the request was received, filters
  /// included, so that the client gets the rejection, not 504 Gateway Timeout (#430). The outbox request is held
  /// until the end of the test, so that the lamp stays in its state.
  @Test
  public void whenEventIsRejectedWhileAnActionIsPendingOverHttpThenTheRejectionIsAnsweredWithinTheResponseTimeout() throws Exception {
    Held heldRequest = new Held(new CompletableFuture<>(), new CompletableFuture<>());
    held.set(heldRequest);
    Listening listener = new NettyHttpServer(stateMachine, inbox, Duration.ofMillis(2500))
        // Takes a second of the response timeout before the request reaches the inbox
        .filter((request, next) -> Mono.delay(Duration.ofSeconds(1)).then(next.apply(request)))
        .listen(0);
    try {
      // The lamp is processing, waiting for the response to its outbox request
      assertNotNull(stateMachine.onEvent(
              inbox.trigger(),
              new HttpRequest<>(PUT, URI.create("/held-external/" + UUID.randomUUID()), Headers.of(), "Hello!".getBytes())
          )
          .blockFirst(Duration.ofSeconds(5)));
      UUID lampId = heldRequest.lampId().get(10, TimeUnit.SECONDS);

      long start = System.nanoTime();
      HttpResponse<byte[]> response = new NettyHttpClient(new NettyHttpClientBuilder().build())
          .exchange(new HttpRequest<>(
              PUT,
              URI.create("http://localhost:" + listener.port() + "/zero/" + lampId),
              Headers.of(),
              null
          ), Duration.ofSeconds(5))
          .block(Duration.ofSeconds(10));
      Duration took = Duration.ofNanos(System.nanoTime() - start);

      assertNotNull(response);
      assertEquals(422, response.statusCode(), new String(response.body() == null ? new byte[0] : response.body()));
      assertThat(ProblemDetail.parse(response.body()).detail()).contains("rejected for state [Processing]");
      assertTrue(took.compareTo(Duration.ofMillis(2500)) < 0, "Took " + took);

      // Once the outbox request is answered, the lamp is switched on, and accepts the request
      heldRequest.released().complete(null);
      HttpResponse<byte[]> accepted = HttpMessageParser.parseResponse(onRequest(PUT, URI.create("/zero/" + lampId), null).data());
      assertEquals(201, accepted.statusCode());
    } finally {
      heldRequest.released().complete(null);
      listener.close();
    }
  }

  /// A request not answered within the response timeout, here as a filter holds it, is answered with 504 Gateway
  /// Timeout
  @Test
  public void whenResponseTimeoutPassesOverHttpThenGatewayTimeout() throws IOException {
    Listening listener = new NettyHttpServer(stateMachine, inbox, Duration.ofMillis(500))
        .filter((request, next) -> Mono.delay(Duration.ofSeconds(5)).then(next.apply(request)))
        .listen(0);
    try {
      HttpResponse<byte[]> response = new NettyHttpClient(new NettyHttpClientBuilder().build())
          .exchange(new HttpRequest<>(
              PUT,
              URI.create("http://localhost:" + listener.port() + "/internal/" + UUID.randomUUID()),
              Headers.of(),
              new ObjectMapper().writeValueAsBytes(new InternalProcess("Hello", 1))
          ), Duration.ofSeconds(5))
          .block(Duration.ofSeconds(5));
      assertEquals(504, response.statusCode());
    } finally {
      listener.close();
    }
  }

  /// The response timeout covers the reading of the body, so a request whose body doesn't come is answered with 504
  /// Gateway Timeout, here one with a body of 10 bytes announced, but never sent, so the request is written to the
  /// socket
  @Test
  public void whenBodyDoesNotComeWithinResponseTimeoutOverHttpThenGatewayTimeout() throws IOException {
    Listening listener = new NettyHttpServer(stateMachine, inbox, Duration.ofMillis(500)).listen(0);
    try (var socket = new Socket("localhost", listener.port())) {
      socket.setSoTimeout(5000);
      socket.getOutputStream().write("PUT /internal/1 HTTP/1.1\r\nHost: localhost\r\nContent-Length: 10\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
      String statusLine = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1)).readLine();
      assertThat(statusLine).startsWith("HTTP/1.1 504");
    } finally {
      listener.close();
    }
  }

  /// A response timeout too long to be told in nanoseconds, as for no timeout, is taken as it is
  @Test
  public void whenResponseTimeoutIsCenturiesOverHttpThenResponse() throws IOException {
    exchangeOverHttp(new NettyHttpServer(stateMachine, inbox, Duration.ofSeconds(Long.MAX_VALUE)), Headers.of());
  }

  @Test
  public void negativeResponseTimeoutIsRejected() {
    assertThatThrownBy(() -> new NettyHttpServer(stateMachine, inbox, Duration.ofSeconds(-1)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void whenFilterRespondsOverHttpThenLaterFiltersAndInboxAreSkipped() {
    List<String> applied = new ArrayList<>();
    Listening listener = new NettyHttpServer(stateMachine, inbox)
        .filter((request, next) -> {
          applied.add("first");
          return next.apply(request);
        })
        .filter((_, _) -> {
          applied.add("second");
          return Mono.just(new HttpResponse<>(401, "Unauthorized"));
        })
        .filter((request, next) -> {
          applied.add("third");
          return next.apply(request);
        })
        .listen(0);
    try {
      HttpResponse<byte[]> response = new NettyHttpClient(new NettyHttpClientBuilder().build())
          .exchange(new HttpRequest<>(
              PUT,
              URI.create("http://localhost:" + listener.port() + "/internal/" + UUID.randomUUID()),
              Headers.of(),
              "{}".getBytes()
          ), Duration.ofSeconds(5))
          .block(Duration.ofSeconds(5));
      assertEquals(401, response.statusCode());
      assertEquals(List.of("first", "second"), applied);
    } finally {
      listener.close();
    }
  }

  @Test
  public void whenZeroingInternalProcessRequestThenAcceptedResponse() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> responseEvent = onRequest(
        PUT,
        URI.create("/internal/" + messageId),
        new ObjectMapper().writeValueAsBytes(new InternalProcess("Hello", 1))
    );
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(201, response.statusCode());
    ProblemDetail problemDetail = ProblemDetail.parse(response.body());
    assertTrue(problemDetail.detail().startsWith("Light is on!"));
    UUID entityId = UUID.fromString(problemDetail.entityId());

    Event<?> zeroResponseEvent = onRequest(PUT, URI.create("/zero/" + entityId), null);
    HttpResponse<byte[]> zeroResponse = HttpMessageParser.parseResponse(zeroResponseEvent.data());
    assertEquals(201, zeroResponse.statusCode());
    assertEquals("Complete", ProblemDetail.parse(zeroResponse.body()).detail());
  }

  @Test
  public void whenRequestWithoutMessageIdIsRepeatedOnSameEntityThenItIsProcessedAgain() throws IOException {
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(onRequest(
        PUT,
        URI.create("/internal/" + UUID.randomUUID()),
        new ObjectMapper().writeValueAsBytes(new InternalProcess("Hello", 1))
    ).data());
    UUID entityId = UUID.fromString(ProblemDetail.parse(response.body()).entityId());

    HttpResponse<byte[]> zero1 = HttpMessageParser.parseResponse(onRequest(PUT, URI.create("/zero/" + entityId), null).data());
    HttpResponse<byte[]> zero2 = HttpMessageParser.parseResponse(onRequest(PUT, URI.create("/zero/" + entityId), null).data());
    assertEquals(201, zero1.statusCode());
    assertEquals(201, zero2.statusCode());
    assertEquals("Complete", ProblemDetail.parse(zero2.body()).detail());
    // A response of its own, not the one of the first request
    assertFalse(Arrays.equals(zero1.body(), zero2.body()));
  }

  @Test
  public void whenCancelInternalProcessRequestThen() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> responseEvent = onRequest(
        PUT,
        URI.create("/internal/" + messageId),
        new ObjectMapper().writeValueAsBytes(new InternalProcess("Hello", 1))
    );
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(201, response.statusCode());
    ProblemDetail problemDetail = ProblemDetail.parse(response.body());
    assertTrue(problemDetail.detail().startsWith("Light is on!"));
    UUID entityId = UUID.fromString(problemDetail.entityId());
    Event<?> cancelResponseEvent = onRequest(DELETE, URI.create("/internal/" + entityId), null);
    HttpResponse<byte[]> cancelResponse = HttpMessageParser.parseResponse(cancelResponseEvent.data());
    assertEquals(201, cancelResponse.statusCode());
  }

  @Test
  public void whenComplexInternalProcessRequestThenComplexInternalProcessResponse() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> responseEvent = onRequest(PUT, URI.create("/complexinternal/" + messageId), "Hello!".getBytes());
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(201, response.statusCode());
    assertTrue(ProblemDetail.parse(response.body()).detail().startsWith("Phew! Light is switched on!"));
  }

  @Test
  public void whenRequestIsRejectedDownstreamThenUnprocessableEntityResponse() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> responseEvent = onRequest(PUT, URI.create("/rejected/" + messageId), "Hello!".getBytes());
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(422, response.statusCode());
    ProblemDetail pd = ProblemDetail.parse(response.body());
    assertThat(pd.detail()).matches("\\[Always rejected event submitted] on \\[Lamp]/.{36} rejected for state \\[Begin].*");
    assertEquals(422, pd.status());
  }

  @Test
  public void whenExternalProcessRequestThenExternalProcessResponse() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> responseEvent = onRequest(PUT, URI.create("/external/" + messageId), "Hello!".getBytes());
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(201, response.statusCode());
    assertTrue(ProblemDetail.parse(response.body()).detail().startsWith("Light is externally switched on!"));
  }

  @Test
  public void whenSubsystemUnavailableThenInternalServerError() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> responseEvent = onRequest(PUT, URI.create("/unavailable/" + messageId), "Hello!".getBytes());
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(500, response.statusCode());
    assertEquals("Subsystem unavailable", ProblemDetail.parse(response.body()).detail());
  }

  /// A response of 500 is an error for monitoring
  @Test
  public void failedRequestIsCompletedWithSeverityError() {
    TransitionModel<?, ?> completion = requests.getFirst().transitions().get(InboxState.Dispatched).stream()
        .filter(transition -> transition.eventType() == FailedRequestCompleted)
        .findFirst()
        .orElseThrow();
    assertEquals(Severity.Error, completion.severity());
  }

  @Test
  public void whenNoBearerTokenThenUnauthorizedWithChallenge() throws IOException {
    Event<?> responseEvent = onRequest(PUT, URI.create("/protected/" + UUID.randomUUID()), "Hello!".getBytes());
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(401, response.statusCode());
    assertEquals("Bearer", response.headerValue("WWW-Authenticate"));
    assertEquals("Authorization header missing", ProblemDetail.parse(response.body()).detail());
  }

  @Test
  public void whenInvalidBearerTokenThenUnauthorizedWithInvalidToken() throws IOException {
    Event<?> responseEvent = onRequest(inbox.trigger(), new HttpRequest<>(
        PUT,
        URI.create("/protected/" + UUID.randomUUID()),
        Headers.of("Authorization", "Bearer not-a-token"),
        "Hello!".getBytes()
    ));
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(401, response.statusCode());
    assertEquals(
        "Bearer error=\"invalid_token\", error_description=\"Bearer token is invalid or expired\"",
        response.headerValue("WWW-Authenticate")
    );
  }

  private HttpResponse<byte[]> onDPoPRequest(String path, String scheme, String token, String proof) throws IOException {
    var headers = Headers.builder().add("Authorization", scheme + " " + token);
    if (proof != null)
      headers.add("DPoP", proof);
    return HttpMessageParser.parseResponse(onRequest(inbox.trigger(), new HttpRequest<>(PUT, URI.create(path), headers.build(), "Hello!".getBytes())).data());
  }

  private static String proof(String path, String token) {
    var claims = TestProofs.claims("PUT", "https://lamps.example.com" + path, java.time.Instant.now()).claim("ath", TestProofs.ath(token));
    return TestProofs.proof(clientKey, claims);
  }

  @Test
  public void whenDPoPTokenWithProofThenAuthorized() throws IOException {
    String path = "/dpop-protected/" + UUID.randomUUID();
    String token = accessToken(true);
    assertEquals(201, onDPoPRequest(path, "DPoP", token, proof(path, token)).statusCode());
  }

  /// The jti of a proof is claimed by the inbox, so the same proof is refused the second time, on any instance
  @Test
  public void whenDPoPProofIsReplayedThenUnauthorizedWithInvalidDPoPProof() throws IOException {
    String path = "/dpop-protected/" + UUID.randomUUID();
    String token = accessToken(true);
    String proof = proof(path, token);
    assertEquals(201, onDPoPRequest(path, "DPoP", token, proof).statusCode());
    HttpResponse<byte[]> replayed = onDPoPRequest(path, "DPoP", token, proof);
    assertEquals(401, replayed.statusCode());
    assertEquals(
        "DPoP algs=\"RS256 PS256 ES256\", error=\"invalid_dpop_proof\", error_description=\"The DPoP proof was used before\"",
        replayed.headerValue("WWW-Authenticate")
    );
    // Another proof of the same key is accepted
    assertEquals(201, onDPoPRequest(path, "DPoP", token, proof(path, token)).statusCode());
  }

  @Test
  public void replayedRequestIsRejectedAsReplayedWithSeverityWarning() {
    TransitionModel<?, ?> rejection = requests.stream().filter(r -> r.name().equals("DPoPProtectedRequest")).findFirst().orElseThrow()
        .transitions().get(com.github.thxmasj.backend.core.EntityType.Begin).getFirst()
        .filters().stream()
        .map(filter -> filter.alternative().model())
        .filter(model -> model.eventType() == HttpInbox.RequestAuthorizedOnce)
        .findFirst().orElseThrow()
        .filters().stream()
        .map(filter -> filter.alternative().model())
        .filter(model -> model.eventType() == HttpInbox.RequestRejectedAsReplayed)
        .findFirst().orElseThrow();
    assertEquals(Severity.Warning, rejection.severity());
  }

  @Test
  public void whenBearerTokenWhereDPoPIsRequiredThenUnauthorized() throws IOException {
    String path = "/dpop-protected/" + UUID.randomUUID();
    HttpResponse<byte[]> response = onDPoPRequest(path, "Bearer", accessToken(false), null);
    assertEquals(401, response.statusCode());
    assertEquals("DPoP algs=\"RS256 PS256 ES256\"", response.headerValue("WWW-Authenticate"));
  }

  @Test
  public void whenDPoPBoundTokenAsBearerTokenThenUnauthorizedWithInvalidToken() throws IOException {
    HttpResponse<byte[]> response = onDPoPRequest("/protected/" + UUID.randomUUID(), "Bearer", accessToken(true), null);
    assertEquals(401, response.statusCode());
    assertThat(response.headerValue("WWW-Authenticate")).startsWith("Bearer error=\"invalid_token\"");
  }

  @Test
  public void whenUnknownIdThenBadRequest() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> responseEvent = onRequest(PUT, URI.create("/handledunknown/" + messageId), "Hello!".getBytes());
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(400, response.statusCode());
    assertEquals("No such entity", ProblemDetail.parse(response.body()).detail());
  }

  @Test
  @Disabled("Sync response (in request/reply session) not possible with reversals triggered by the resolver")
  public void whenLongExternalProcessRequestThenRollback() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> responseEvent = onRequest(PUT, URI.create("/long-external/" + messageId), "Hello!".getBytes());
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(201, response.statusCode());
    assertTrue(ProblemDetail.parse(response.body()).detail().startsWith("Light is externally switched on!"));
  }

  @Test
  @Disabled("TODO")
  public void whenOneWayRequestThenTimeout() throws IOException {
    Event<?> responseEvent = onRequest(PUT, URI.create("/oneway/xxx"), "Hello!".getBytes());
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertEquals(201, response.statusCode());
    assertTrue(ProblemDetail.parse(response.body()).detail().startsWith("Light is on!"));
  }

  @Test
  public void whenDuplicateRequestThenRespondWithSameResponse() throws IOException {
    String messageId = UUID.randomUUID().toString();
    InternalProcess body = new InternalProcess("Static", 0);
    HttpResponse<byte[]> response1 = HttpMessageParser.parseResponse(onInternalRequest(messageId, body).data());
    assertEquals(201, response1.statusCode());
    assertTrue(ProblemDetail.parse(response1.body()).detail().startsWith("Light is on!"));
    HttpResponse<byte[]> response2 = HttpMessageParser.parseResponse(onInternalRequest(messageId, body).data());
    assertEquals(201, response2.statusCode());
    assertArrayEquals(response1.body(), response2.body());
  }

  @Test
  public void whenNonDuplicateRequestWithSameMessageIdThenRespondWithBadRequest() throws IOException {
    String messageId = UUID.randomUUID().toString();
    HttpResponse<byte[]> response1 = HttpMessageParser.parseResponse(onInternalRequest(
        messageId,
        new InternalProcess("A", 1)
    ).data());
    assertTrue(ProblemDetail.parse(response1.body()).detail().startsWith("Light is on!"));
    HttpResponse<byte[]> response2 = HttpMessageParser.parseResponse(onInternalRequest(
        messageId,
        new InternalProcess("B", 2)
    ).data());
    assertEquals(400, response2.statusCode());
    assertEquals("Conflict", ProblemDetail.parse(response2.body()).detail());
  }

  @Test
  public void whenRollbackWithMessageIdInContentThenRolledBack() throws IOException {
    String messageId = UUID.randomUUID().toString();
    HttpResponse<byte[]> request = HttpMessageParser.parseResponse(onRequest(PUT, URI.create("/reversible/" + messageId), asJson(new InternalProcess("Hello!", 1))).data());
    assertEquals(201, request.statusCode());
    HttpResponse<byte[]> rollback = HttpMessageParser.parseResponse(onRequest(POST, URI.create("/reversals"), asJson(new Reversal(messageId))).data());
    assertEquals(201, rollback.statusCode());
    assertEquals("Rolled back", ProblemDetail.parse(rollback.body()).detail());
  }

  @Test
  public void whenRollbackWithInvalidContentThenBadRequest() throws IOException {
    HttpResponse<byte[]> rollback = HttpMessageParser.parseResponse(onRequest(POST, URI.create("/reversals"), "not json".getBytes()).data());
    assertEquals(400, rollback.statusCode());
    assertTrue(ProblemDetail.parse(rollback.body()).detail().startsWith("Invalid request body"));
  }

  @Test
  public void whenRollbackWithoutMessageIdInContentThenBadRequest() throws IOException {
    HttpResponse<byte[]> rollback = HttpMessageParser.parseResponse(onRequest(POST, URI.create("/reversals"), asJson(new Reversal(null))).data());
    assertEquals(400, rollback.statusCode());
    assertEquals("Unable to parse message id: messageId missing", ProblemDetail.parse(rollback.body()).detail());
  }

  @Test
  public void whenRollbackAfterRequestCompletedThenRespondOk() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> responseEvent = onInternalRequest(messageId, new InternalProcess("Hello!", 100));
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    assertTrue(ProblemDetail.parse(response.body()).detail().startsWith("Light is on!"));
    Event<?> rollbackResponseEvent = onRollbackRequest(messageId);
    HttpResponse<byte[]> rollbackResponse = HttpMessageParser.parseResponse(rollbackResponseEvent.data());
    assertEquals(201, rollbackResponse.statusCode());
    assertEquals("Rolled back", ProblemDetail.parse(rollbackResponse.body()).detail());
  }

  @Test
  public void whenRollbackBeforeRequestThenRespondOk() throws IOException {
    String messageId = UUID.randomUUID().toString();
    Event<?> rollbackResponseEvent = onRollbackRequest(messageId);
    HttpResponse<byte[]> rollbackResponse = HttpMessageParser.parseResponse(rollbackResponseEvent.data());
    assertEquals(201, rollbackResponse.statusCode());
    assertEquals("Nothing to roll back", ProblemDetail.parse(rollbackResponse.body()).detail());

    // Verify that a request coming in afterward is rejected (422)
    Event<?> responseEvent = onInternalRequest(messageId, new InternalProcess("Hello!", 123));
    HttpResponse<byte[]> response = HttpMessageParser.parseResponse(responseEvent.data());
    var detail = ProblemDetail.parse(response.body()).detail();
    assertEquals(422, response.statusCode());
    assertEquals("Rolled back", ProblemDetail.parse(response.body()).detail());
  }

  /// The same process event is triggered by two inbox requests, and the response triggered on the group goes to the
  /// inbox request of the session
  @Test
  public void responseOnRequestGroupGoesToInboxRequestOfSession() throws IOException {
    HttpResponse<byte[]> internal = HttpMessageParser.parseResponse(onInternalRequest(UUID.randomUUID().toString(), new InternalProcess("A", 1)).data());
    assertEquals(201, internal.statusCode());
    HttpResponse<byte[]> other = HttpMessageParser.parseResponse(onRequest(PUT, URI.create("/other-internal/" + UUID.randomUUID()), null).data());
    assertEquals(201, other.statusCode());
    assertTrue(ProblemDetail.parse(other.body()).detail().startsWith("Light is on!"));
  }

  /// Another inbox has a routing model of its own, with the id of the one the state machine runs, which may route to
  /// other requests
  @Test
  public void listenerOfAnotherInboxIsRejected() {
    assertThatThrownBy(() -> new NettyHttpServer(stateMachine, HttpInbox.of(requests)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("doesn't run the request routing of the inbox");
  }

  /// The inbox asks for no transitions until its entity types are asked for, so it may be a constant declared before
  /// what the transitions refer to
  @Test
  public void inboxAsksForNoTransitionsWhenCreated() {
    var notYet = EntityType.of("NotYet", UUID.randomUUID(), () -> {
      throw new IllegalStateException("Transitions asked for");
    });
    var request = HttpInboxRequest.matching(m -> m.requestLine().matches("PUT /not-yet")).noContent()
        .process(BellRung, notYet, newEntity())
        .build("NotYetRequest", UUID.randomUUID());
    var inbox = HttpInbox.of(List.of(request));
    assertThat(inbox.requests()).containsExactly(request);
    assertThatThrownBy(inbox::entityTypes).hasMessage("Transitions asked for");
  }

  @Test
  public void listenerOfAStateMachineWithoutAnInboxIsRejected() throws Exception {
    // With a database client of its own, which closing it closes
    try (var withoutInbox = StateMachine.builder(List.of(Chime), Init.database(), Init.newClient(), UUID.randomUUID().toString())
        .createSchema(Init.migrationDataSource(), "Test")
        .disableDelayedWorker()
        .disableConditionalWorker()
        .build()) {
      assertThatThrownBy(() -> new NettyHttpServer(withoutInbox, inbox))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("doesn't run the request routing of the inbox");
    }
  }

  @Test
  public void requestGroupIncludesInboxRequestsOnly() {
    assertTrue(Request.includes(InternalRequest));
    assertFalse(Request.includes(Lamp));
    assertFalse(Request.includes(inbox.requestRouting()));
  }

  /// A group has no entities of its own, so it gets no event types, while each inbox request has the response event
  /// types triggered on the group
  @Test
  public void eventTypesAreRegisteredForInboxRequestsNotForTheGroup() {
    var eventTypes = EventTypes.eventTypesByEntityType(stateMachine.entityTypes());
    assertFalse(eventTypes.containsKey(Request));
    for (HttpInboxRequest<?> request : requests)
      assertThat(eventTypes.get(request)).contains(RequestCompleted, FailedRequestCompleted, InvalidRequestCompleted);
  }

  @Test
  public void entityOfGroupCanOnlyBeIdentifiedBySession() {
    var trigger = new EventTrigger.Immediate<HttpRequest<byte[]>, HttpRequest<byte[]>, Void>(
        HttpInbox.RequestReceived,
        d -> d,
        _ -> EntitySelector.entityId(UUID.randomUUID()),
        Request
    );
    assertThatThrownBy(() -> stateMachine.onEvent(trigger, new HttpRequest<>(PUT, URI.create("/x"), Headers.of(), null)).blockLast(Duration.ofSeconds(5)))
        .hasMessageContaining("can only be identified by the session");
  }

  @Test
  public void whenContentMatchesProcessThenItsEventIsTriggered() throws IOException {
    HttpResponse<byte[]> internal = onContentRequest(UUID.randomUUID().toString(), "internal");
    assertEquals(201, internal.statusCode());
    assertTrue(ProblemDetail.parse(internal.body()).detail().startsWith("Light is on!"));
    HttpResponse<byte[]> unavailable = onContentRequest(UUID.randomUUID().toString(), "unavailable");
    assertEquals(500, unavailable.statusCode());
    assertEquals("Subsystem unavailable", ProblemDetail.parse(unavailable.body()).detail());
  }

  /// The processes of an endpoint have their own input and selector: `zero` switches the existing lamp of the path
  @Test
  public void whenContentMatchesProcessThenItsInputAndSelectorAreUsed() throws IOException {
    HttpResponse<byte[]> created = onContentRequest(UUID.randomUUID().toString(), "internal");
    UUID lamp = UUID.fromString(ProblemDetail.parse(created.body()).entityId());
    HttpResponse<byte[]> zeroed = onContentRequest(lamp.toString(), "zero");
    assertEquals(201, zeroed.statusCode());
    assertEquals("Complete", ProblemDetail.parse(zeroed.body()).detail());
  }

  @Test
  public void whenContentMatchesNoProcessThenBadRequest() throws IOException {
    HttpResponse<byte[]> response = onContentRequest(UUID.randomUUID().toString(), "other");
    assertEquals(400, response.statusCode());
    assertEquals("No process for the content", ProblemDetail.parse(response.body()).detail());
  }

  @Test
  public void diagramOfContentRequestShowsTheChoiceOfProcess() throws IOException {
    File file = new StateDiagramFormatter(ContentRequest).formatToImage(Files.createTempDirectory("inbox").toString());
    assertThat(Files.readString(file.toPath()))
        .contains("Request dispatched [a == internal]", "Request dispatched [a == unavailable]", "Request dispatched [a == zero]");
  }

  @Test
  public void processWithoutContentPredicateMustBeLast() {
    assertThatThrownBy(() -> HttpInboxRequest.matching(_ -> true).noContent()
        .process(InternalProcessingRequested, Lamp, newEntity())
        .process(when("any", _ -> true), LampSwitchedOn, Lamp, newEntity())
        .build("Invalid", UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must be the last one");
  }

  @Test
  public void processesOfRequestWithRollbackMustHaveTheSameEntityType() {
    assertThatThrownBy(() -> HttpInboxRequest.matching(_ -> true).noContent()
        .deduplicateOn(parseMessageId("(.*)", 1))
        .process(when("one", _ -> true), InternalProcessingRequested, Lamp, newEntity())
        .process(InternalProcessingRequested, EntityType.of("Other", UUID.randomUUID(), Map::of), newEntity())
        .rollback(Rollback.matching(_ -> false).noContent().deduplicateOn(parseMessageId("(.*)", 1)))
        .build("Invalid", UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must have the same entity type");
  }

  /// A client using the message id of a request of one type for a request of another type gets 400 Conflict, as for
  /// another request of the same type
  @Test
  public void whenSameMessageIdForAnotherRequestTypeThenConflict() throws IOException {
    String messageId = UUID.randomUUID().toString();
    HttpResponse<byte[]> first = HttpMessageParser.parseResponse(onInternalRequest(messageId, new InternalProcess("A", 1)).data());
    assertEquals(201, first.statusCode());
    HttpResponse<byte[]> second = HttpMessageParser.parseResponse(onRequest(PUT, URI.create("/complexinternal/" + messageId), "Hello!".getBytes()).data());
    assertEquals(400, second.statusCode());
    assertEquals("Conflict", ProblemDetail.parse(second.body()).detail());
  }

  /// The first request with the message id was rejected by the application, so it has no accepted request to compare
  /// with
  @Test
  public void whenSameMessageIdAsRejectedRequestOfAnotherTypeThenConflict() throws IOException {
    String messageId = UUID.randomUUID().toString();
    HttpResponse<byte[]> first = HttpMessageParser.parseResponse(onRequest(PUT, URI.create("/rejected/" + messageId), "Hello!".getBytes()).data());
    assertEquals(422, first.statusCode());
    HttpResponse<byte[]> second = HttpMessageParser.parseResponse(onInternalRequest(messageId, new InternalProcess("A", 1)).data());
    assertEquals(400, second.statusCode());
    assertEquals("Conflict", ProblemDetail.parse(second.body()).detail());
  }

  @Test
  public void whenRejectedRequestIsRepeatedThenRespondWithSameResponse() throws IOException {
    String messageId = UUID.randomUUID().toString();
    HttpResponse<byte[]> first = HttpMessageParser.parseResponse(onRequest(PUT, URI.create("/rejected/" + messageId), "Hello!".getBytes()).data());
    assertEquals(422, first.statusCode());
    HttpResponse<byte[]> second = HttpMessageParser.parseResponse(onRequest(PUT, URI.create("/rejected/" + messageId), "Hello!".getBytes()).data());
    assertEquals(422, second.statusCode());
    assertArrayEquals(first.body(), second.body());
  }

  private HttpResponse<byte[]> onContentRequest(String id, String a) throws IOException {
    return HttpMessageParser.parseResponse(onRequest(PUT, URI.create("/content/" + id), asJson(new InternalProcess(a, 0))).data());
  }

  @Test
  public void whenRollbackBeforeRequestIsRepeatedThenRespondWithSameResponse() throws IOException {
    String messageId = UUID.randomUUID().toString();
    HttpResponse<byte[]> first = HttpMessageParser.parseResponse(onRollbackRequest(messageId).data());
    assertEquals("Nothing to roll back", ProblemDetail.parse(first.body()).detail());
    // A retry, with another correlation id, which the normalizer removes
    HttpResponse<byte[]> second = onRollbackRequest(messageId, Headers.of("X-Correlation-Id", "retry"));
    assertEquals(201, second.statusCode());
    assertArrayEquals(first.body(), second.body());
  }

  /// A repeated rollback with the same message id which differs from the first after normalizing is another rollback,
  /// not a retry, as for requests
  @Test
  public void whenAnotherRollbackOfRolledBackRequestThenConflict() throws IOException {
    String messageId = UUID.randomUUID().toString();
    onInternalRequest(messageId, new InternalProcess("Hello!", 100));
    HttpResponse<byte[]> first = onRollbackRequest(messageId, Headers.of("X-Reason", "Cancelled"));
    assertEquals("Rolled back", ProblemDetail.parse(first.body()).detail());
    HttpResponse<byte[]> second = onRollbackRequest(messageId, Headers.of("X-Reason", "Timed out"));
    assertEquals(400, second.statusCode());
    assertEquals("Conflict", ProblemDetail.parse(second.body()).detail());
  }

  /// Without a normalizer a rollback is compared as it is, so a retry with another correlation id is another rollback
  @Test
  public void whenRollbackWithoutNormalizerIsRetriedWithAnotherCorrelationIdThenConflict() throws IOException {
    String messageId = UUID.randomUUID().toString();
    onRequest(PUT, URI.create("/owned/" + messageId), asJson(new InternalProcess("alice", 1)));
    HttpResponse<byte[]> first = onOwnedRollback(messageId, Headers.of("X-Owner", "alice", "X-Correlation-Id", "first"));
    assertEquals("Rolled back", ProblemDetail.parse(first.body()).detail());
    HttpResponse<byte[]> second = onOwnedRollback(messageId, Headers.of("X-Owner", "alice", "X-Correlation-Id", "retry"));
    assertEquals(400, second.statusCode());
    assertEquals("Conflict", ProblemDetail.parse(second.body()).detail());
  }

  @Test
  public void whenRollbackAfterRequestIsRepeatedThenRespondWithSameResponse() throws IOException {
    String messageId = UUID.randomUUID().toString();
    onInternalRequest(messageId, new InternalProcess("Hello!", 100));
    HttpResponse<byte[]> first = HttpMessageParser.parseResponse(onRollbackRequest(messageId).data());
    assertEquals("Rolled back", ProblemDetail.parse(first.body()).detail());
    HttpResponse<byte[]> second = HttpMessageParser.parseResponse(onRollbackRequest(messageId).data());
    assertEquals(201, second.statusCode());
    assertArrayEquals(first.body(), second.body());
  }

  @Test
  public void whenRollbackOfRequestAuthorizedByBodyThenRollbackIsAuthorizedByItsOwnAuthorizer() throws IOException {
    String messageId = UUID.randomUUID().toString();
    HttpResponse<byte[]> request = HttpMessageParser.parseResponse(onRequest(PUT, URI.create("/owned/" + messageId), asJson(new InternalProcess("alice", 1))).data());
    assertEquals(201, request.statusCode());
    HttpResponse<byte[]> rollback = onOwnedRollback(messageId, Headers.of("X-Owner", "alice"));
    assertEquals(201, rollback.statusCode());
    assertEquals("Rolled back", ProblemDetail.parse(rollback.body()).detail());
  }

  @Test
  public void whenRollbackIsRefusedByItsAuthorizerThenRefusalResponse() throws IOException {
    HttpResponse<byte[]> rollback = onOwnedRollback(UUID.randomUUID().toString(), Headers.of());
    assertEquals(400, rollback.statusCode());
    assertEquals("Owner missing", ProblemDetail.parse(rollback.body()).detail());
  }

  /// A message id is the authorized subject's, so another subject's rollback has nothing to roll back
  @Test
  public void whenRollbackByAnotherSubjectThenNothingToRollBack() throws IOException {
    String messageId = UUID.randomUUID().toString();
    onRequest(PUT, URI.create("/owned/" + messageId), asJson(new InternalProcess("alice", 1)));
    HttpResponse<byte[]> rollback = onOwnedRollback(messageId, Headers.of("X-Owner", "bob"));
    assertEquals(201, rollback.statusCode());
    assertEquals("Nothing to roll back", ProblemDetail.parse(rollback.body()).detail());
  }

  @Test
  public void rollbackOfRequestWithAuthorizerNeedsAnAuthorizer() {
    assertThatThrownBy(() -> HttpInboxRequest.matching(_ -> true).noContent()
        .deduplicateOn(parseMessageId("(.*)", 1))
        .authorizer((_, _) -> Authorizations.authorized("alice"))
        .process(InternalProcessingRequested, Lamp, newEntity())
        .rollback(Rollback.matching(_ -> false).noContent().deduplicateOn(parseMessageId("(.*)", 1)))
        .build("Invalid", UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("needs an authorizer");
  }

  @Test
  public void rollbackOfRequestWithoutAuthorizerCanNotHaveAnAuthorizer() {
    assertThatThrownBy(() -> HttpInboxRequest.matching(_ -> true).noContent()
        .deduplicateOn(parseMessageId("(.*)", 1))
        .process(InternalProcessingRequested, Lamp, newEntity())
        .rollback(Rollback.matching(_ -> false).noContent().deduplicateOn(parseMessageId("(.*)", 1)).authorizer((_, _) -> Authorizations.authorized("alice")))
        .build("Invalid", UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("can't have an authorizer");
  }

  static final EntityType Chime = EntityType.of("Chime", UUID.fromString("b8d3f6a1-2e47-4c09-9b5a-6f1c8e4d2a73"), HttpInboxTest::chimeTransitions);
  static final EventType<Void, Void> BellRung = EventType.of("Bell rung", UUID.fromString("d6f2a9c4-1b85-4e37-8a0d-3c7e5f9b1a26"));
  static final EventType<Void, Void> ChimeRung = EventType.of("Chime rung", UUID.fromString("7a4c2e9f-5d18-4b63-b1e0-8f6d3a2c9e54"));
  static final ResponseEventType<String> Rang = new ResponseEventType<>(
      "Rang",
      UUID.fromString("2f9b6d3e-8c41-4a75-9e0b-5d7a1c4f8e62"),
      DataType.string()
  );

  static final EventType<Void, Void> BellPolished = EventType.of("Bell polished", UUID.fromString("5e8a3c1f-9b26-4d70-a4e3-1c7f2b9d6e08"));
  static final EventType<Void, Void> BellScheduled = EventType.of("Bell scheduled", UUID.fromString("c9f1b4e7-3a62-4d8c-8e05-7b2d6a9c1f34"));

  /// A bell, which responds itself, or through the chime it rings, when it is rung. When it is polished it gives no
  /// response, and when it is scheduled it is rung later, in another session.
  enum BellStates implements State {Rung, Polished, Scheduled}

  private static EntityType bell(boolean throughChime) {
    return EntityType.of("Bell", UUID.fromString("4c1e8a2f-7d36-4b95-a0f8-9e2d5b7c3a16"), () -> Map.of(
        Begin, List.of(
            ring(throughChime),
            onEvent(BellPolished).to(BellStates.Polished).output(),
            onEvent(BellScheduled).to(BellStates.Scheduled).assembleInput().trigger(BellRung).after(_ -> Duration.ofMinutes(1)).output()
        ),
        // Rung later, when scheduled
        BellStates.Scheduled, List.of(ring(throughChime)),
        BellStates.Rung, List.of(),
        BellStates.Polished, List.of()
    ));
  }

  private static TransitionModel<Void, Void> ring(boolean throughChime) {
    return throughChime ?
        onEvent(BellRung).to(BellStates.Rung).trigger(ChimeRung).on(Chime).identifiedBy(newEntityId()).output() :
        onEvent(BellRung).to(BellStates.Rung).trigger(Rang).with(_ -> "Ding").on(Request).identifiedBy(entityIdFromSession()).output();
  }

  private static Map<State, List<TransitionModel<?, ?>>> chimeTransitions() {
    return Map.of(
        Begin, List.of(
            onEvent(ChimeRung).to(BellStates.Rung).trigger(Rang).with(_ -> "Dong").on(Request).identifiedBy(entityIdFromSession()).output()
        ),
        BellStates.Rung, List.of()
    );
  }

  private static HttpInboxRequest.Builder<Void> bellRequest(EntityType bell) {
    return HttpInboxRequest.matching(m -> m.requestLine().matches("PUT /bell")).noContent().process(BellRung, bell, newEntity());
  }

  @Test
  public void responseGivenByProcessMustBeTakenByTheRequest() {
    var bell = bell(false);
    var request = bellRequest(bell).build("BellRequest", UUID.randomUUID());
    assertThatThrownBy(() -> HttpInbox.of(List.of(request)).entityTypes())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("The inbox request BellRequest doesn't take the reply Rang, which Bell rung on Bell triggers on Request");
  }

  @Test
  public void responseGivenByEntityTypeTheProcessTriggersMustBeTakenByTheRequest() {
    var bell = bell(true);
    var request = bellRequest(bell).build("BellRequest", UUID.randomUUID());
    assertThatThrownBy(() -> HttpInbox.of(List.of(request)).entityTypes())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("The inbox request BellRequest doesn't take the reply Rang, which Chime rung on Chime triggers on Request");
  }

  /// Two requests on the bell, where only ringing it gives a custom response: only the request ringing it takes it
  @Test
  public void requestTakesOnlyTheResponsesOfItsOwnProcesses() {
    var bell = bell(true);
    var ring = bellRequest(bell).response(Rang, _ -> new HttpResponse<>(200, "OK")).build("RingRequest", UUID.randomUUID());
    var polish = HttpInboxRequest.matching(m -> m.requestLine().matches("PUT /bell/polish")).noContent()
        .process(BellPolished, bell, newEntity())
        .build("PolishRequest", UUID.randomUUID());
    assertThat(EntityType.reachable(HttpInbox.of(List.of(polish, ring)).entityTypes())).contains(ring, polish, bell, Chime);
  }

  /// Ringing the bell later is in another session, which the check doesn't follow
  @Test
  public void delayedTriggerIsNotFollowed() {
    var bell = bell(false);
    var schedule = HttpInboxRequest.matching(m -> m.requestLine().matches("PUT /bell/schedule")).noContent()
        .process(BellScheduled, bell, newEntity())
        .build("ScheduleRequest", UUID.randomUUID());
    assertThat(EntityType.reachable(HttpInbox.of(List.of(schedule)).entityTypes())).contains(schedule, bell);
  }

  @Test
  public void responseTakenByTheRequestPassesTheCheck() {
    var bell = bell(true);
    var request = bellRequest(bell).response(Rang, _ -> new HttpResponse<>(200, "OK")).build("BellRequest", UUID.randomUUID());
    // The chime is reached only through the bell
    assertThat(EntityType.reachable(HttpInbox.of(List.of(request)).entityTypes())).contains(request, bell, Chime);
  }

  static final EventType<Void, Void> Relayed = EventType.of("Relayed", UUID.fromString("e3a7c9d1-6b24-4f80-9c15-2d8f4a6b3e97"));

  /// The relay sends a request to an inbox request of another inbox, which rings the bell. The response of the bell is
  /// the other inbox request's, so the relay's request doesn't take it.
  @Test
  public void requestOfAnotherInboxIsNotFollowed() {
    var ring = bellRequest(bell(false)).response(Rang, _ -> new HttpResponse<>(200, "OK")).build("RingRequest", UUID.randomUUID());
    var relay = EntityType.of("Relay", UUID.randomUUID(), () -> Map.of(
        Begin, List.of(
            onEvent(Relayed).to(BellStates.Rung)
                .trigger(HttpInbox.RequestReceived).with(_ -> new HttpRequest<>(PUT, URI.create("/bell"), Headers.none(), null))
                .on(ring).identifiedBy(newEntityId())
                .output()
        ),
        BellStates.Rung, List.of()
    ));
    var relayRequest = HttpInboxRequest.matching(m -> m.requestLine().matches("PUT /relay")).noContent()
        .process(Relayed, relay, newEntity())
        .build("RelayRequest", UUID.randomUUID());
    assertThat(EntityType.reachable(HttpInbox.of(List.of(relayRequest)).entityTypes())).contains(relayRequest, relay, ring);
  }

  private HttpResponse<byte[]> onOwnedRollback(String messageId, Headers headers) throws IOException {
    return HttpMessageParser.parseResponse(onRequest(inbox.trigger(), new HttpRequest<>(
        DELETE,
        URI.create("/owned/messages/" + messageId),
        headers,
        null
    )).data());
  }

  @Test
  public void formatModel() throws IOException {
    System.out.println(new StateDiagramFormatter(HttpInbox.of(requests).requestRouting()).formatToImage("/tmp"));
    System.out.println(new StateDiagramFormatter(InternalRequest).formatToImage("/tmp"));
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  private record ProblemDetail(String type, String title, int status, String detail, String entityId) {

    static ProblemDetail parse(byte[] body) throws IOException {
      var reader = new ObjectMapper().readerFor(ProblemDetail.class);
      return reader.readValue(body);
    }

  }

  private Event<?> onInternalRequest(String messageId, InternalProcess body) {
    return onRequest(PUT, URI.create("/internal/" + messageId), asJson(body));
  }

  private static AccessTokenVerifier verifier() {
    return new AccessTokenVerifier(
        new JWKSet(issuerKey).toPublicJWKSet().toString(),
        URI.create("https://idp.example.com"),
        Set.of(),
        Clock.systemUTC()
    );
  }

  private static com.nimbusds.jose.jwk.RSAKey issuerKey() {
    try {
      return new RSAKeyGenerator(2048).keyID("test").generate();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  /// An access token with the scope `payments`, bound to the key of the client if `bound`
  private static String accessToken(boolean bound) {
    var claims = new com.nimbusds.jwt.JWTClaimsSet.Builder()
        .issuer("https://idp.example.com")
        .subject("https://wallet.example.com")
        .claim("client_id", "wallet")
        .claim("scope", "payments")
        .expirationTime(new java.util.Date(System.currentTimeMillis() + 60_000));
    if (bound)
      claims.claim("cnf", Map.of("jkt", TestProofs.thumbprint(clientKey)));
    var jwt = new com.nimbusds.jwt.SignedJWT(
        new com.nimbusds.jose.JWSHeader.Builder(com.nimbusds.jose.JWSAlgorithm.RS256).type(new com.nimbusds.jose.JOSEObjectType("at+jwt")).keyID("test").build(),
        claims.build()
    );
    try {
      jwt.sign(new com.nimbusds.jose.crypto.RSASSASigner(issuerKey));
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
    return jwt.serialize();
  }

  private <T> byte[] asJson(T value) {
    return new ObjectMapper().writeValueAsBytes(value);
  }

  private Event<?> onRequest(Method method, URI uri, byte[] body) {
    return onRequest(inbox.trigger(), new HttpRequest<>(method, uri, Headers.of(), body));
  }

  private Event<?> onRollbackRequest(String messageId) {
    return onRequest(DELETE, URI.create("/lamps/messages/" + messageId), null);
  }

  private static HttpRequest<byte[]> withoutCorrelationId(HttpRequest<byte[]> m) {
    return new HttpRequest<>(m.method(), m.uri(), m.headers().without("X-Correlation-Id"), m.body());
  }

  private HttpResponse<byte[]> onRollbackRequest(String messageId, Headers headers) throws IOException {
    return HttpMessageParser.parseResponse(onRequest(inbox.trigger(), new HttpRequest<>(
        DELETE,
        URI.create("/lamps/messages/" + messageId),
        headers,
        null
    )).data());
  }

  private Event<?> onRequest(EventTrigger.Immediate<HttpRequest<byte[]>, ?, ?> eventTrigger, HttpRequest<byte[]> requestMessage) {
    System.out.println(getClass().getSimpleName() + ": onRequest(...) with " + requestMessage.requestLine());
    return stateMachine.onEvent(eventTrigger, requestMessage)
        .doOnNext(e -> System.out.println("Test got response: " + e.type().name()))
        .switchIfEmpty(Mono.defer(() -> Mono.error(new RuntimeException("Test error"))))
        // First event is the triggered event.
        .skip(1)
        // Second event is the response event.
        .next()
        .block(Duration.ofSeconds(5));
  }
}
