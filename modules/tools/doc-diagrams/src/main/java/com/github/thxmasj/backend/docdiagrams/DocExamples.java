package com.github.thxmasj.backend.docdiagrams;

import com.github.thxmasj.backend.http.outbox.HttpOutbox;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.entityId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.parseMessageId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.when;
import static com.github.thxmasj.backend.templates.cardpayment.DummyTransitions.atLeastOnce;
import static com.github.thxmasj.backend.templates.cardpayment.DummyTransitions.dispatcher;
import static com.github.thxmasj.backend.templates.cardpayment.DummyTransitions.reversibleDispatcher;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.Identifiable;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.inbox.Authorizations;
import com.github.thxmasj.backend.http.inbox.Refused;
import com.github.thxmasj.backend.transport.inbox.Authorization;
import com.github.thxmasj.backend.transport.inbox.Authorizer;
import com.github.thxmasj.backend.transport.inbox.RoutedRequest;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest.Rollback;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest;
import com.github.thxmasj.backend.transport.outbox.AtLeastOnce;
import com.github.thxmasj.backend.transport.outbox.AtMostOnce;
import com.github.thxmasj.backend.transport.outbox.AtMostOnceDispatcher;
import com.github.thxmasj.backend.transport.outbox.AtMostOnceWithRollbackDispatcher;
import com.github.thxmasj.backend.http.outbox.HttpClient;
import com.github.thxmasj.backend.http.outbox.JsonResponseValidator;
import com.github.thxmasj.backend.templates.cardpayment.CardPayments;
import com.github.thxmasj.backend.templates.cardpayment.DummyTransitions;
import com.github.thxmasj.backend.templates.cardpayment.PaymentEvent;
import com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds;
import com.github.thxmasj.backend.templates.cardpayment.SettlementTransitions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import reactor.core.publisher.Mono;

/// The entity types of the code examples in the documentation, written as the examples show them, so that the diagram
/// under an example is drawn from the entity type the example creates. What the examples take from their surroundings,
/// such as an HTTP client or an authorizer verifying bearer tokens, is given here by something which draws the same
/// diagram.
final class DocExamples {

  private DocExamples() {}

  // Stands in for HttpInbox.bearerToken(verifier, "orders"), as a verifier needs the keys of an issuer. The diagram is
  // the same for any authorizer.
  private static <T> BiFunction<HttpRequest<byte[]>, T, Authorization<Refused>> bearerToken() {
    return (_, _) -> Authorizations.authorized("client");
  }

  // Stands in for HttpInbox.dpopToken(verifier, proofs, "payments"), which may authorize a request once, for the jti
  // of its proof. The diagram is the same for any authorizer which may.
  private static <T> Authorizer<HttpRequest<byte[]>, T, Refused> dpopToken() {
    return Authorizer.once((_, _) -> Authorizations.authorized("client"));
  }

  private static final HttpClient httpClient = null;

  // docs/inbox.md

  record Order(String item) {}

  static final EntityType Orders = EntityType.of("Orders", UUID.fromString("6f0a6c55-2a3e-4a0b-9d3c-1c4f6d2b7e10"), Map::of);

  static final EventType<Order, Void> OrderPlaced = EventType.of(
      "Order placed",
      UUID.fromString("0d9b3f4e-8c1a-4e57-b2f6-3a7d5c9e1b24"),
      DataType.json(Order.class),
      DataType.none()
  );

  static final HttpInboxRequest<Order> PlaceOrder = HttpInboxRequest
      .matching(m -> m.method() == Method.PUT && m.uri().getPath().startsWith("/orders/"))
      .contentParser(HttpInbox.jsonParser(Order.class))
      .deduplicateOn(parseMessageId("PUT /orders/(.*)", 1))
      .authorizer(bearerToken())
      .process(OrderPlaced, Orders, RoutedRequest::body, newEntity())
      .build("PlaceOrder", UUID.fromString("2b7c9e14-5d3f-4a68-8e0b-7f1a6c3d9e52"));

  static final HttpInboxRequest<Order> PlaceOrderWithRollback = HttpInboxRequest
      .matching(m -> m.method() == Method.PUT && m.uri().getPath().startsWith("/orders/"))
      .contentParser(HttpInbox.jsonParser(Order.class))
      .deduplicateOn(parseMessageId("PUT /orders/(.*)", 1))
      .authorizer(bearerToken())
      .process(OrderPlaced, Orders, RoutedRequest::body, newEntity())
      .rollback(Rollback
          .matching(m -> m.method() == Method.DELETE && m.uri().getPath().startsWith("/orders/"))
          .noContent()
          .deduplicateOn(parseMessageId("DELETE /orders/(.*)", 1))
          .authorizer(bearerToken()))
      .build("PlaceOrder", UUID.fromString("2b7c9e14-5d3f-4a68-8e0b-7f1a6c3d9e52"));

  // docs/http.md, DPoP-bound access tokens

  record Payment(String invoice, long amount) {}

  static final EntityType Payments = EntityType.of("Payments", UUID.fromString("8d3f6a21-4c7e-4b95-a0d2-5e9b1c7f3a68"), Map::of);

  static final EventType<Payment, Void> PaymentRequested = EventType.of(
      "Payment requested",
      UUID.fromString("c41e7b93-2d58-4f6a-9b03-7a6e2d8c5f14"),
      DataType.json(Payment.class),
      DataType.none()
  );

  static final HttpInboxRequest<Payment> PayInvoice = HttpInboxRequest
      .matching(m -> m.method() == Method.PUT && m.uri().getPath().startsWith("/payments/"))
      .contentParser(HttpInbox.jsonParser(Payment.class))
      .deduplicateOn(parseMessageId("PUT /payments/(.*)", 1))
      .authorizer(dpopToken())
      .process(PaymentRequested, Payments, RoutedRequest::body, newEntity())
      .build("PayInvoice", UUID.fromString("e2a9c7d4-6b31-4f8e-95c0-3d7f1a8b4e26"));

  enum EnrolmentStatus {ACCEPTED, REJECTED}

  record EnrolmentResult(String messageId, EnrolmentStatus status, UUID tokenReference) {}

  static final EntityType PaymentToken = EntityType.of("PaymentToken", UUID.fromString("9a2e5c71-3b8d-4f04-a6e9-2d7c1b5f8e33"), Map::of);

  static final EventType<EnrolmentResult, Void> Activate = EventType.of(
      "Activate",
      UUID.fromString("4c8e1a9f-6b2d-4e73-9f05-8a3c7d1e6b49"),
      DataType.json(EnrolmentResult.class),
      DataType.none()
  );

  static final EventType<Void, Void> Reject = EventType.of("Reject", UUID.fromString("e7b3d2a6-9c4f-4a18-b5e0-6d1f8c2a7e95"));

  static final HttpInboxRequest<EnrolmentResult> EnrolmentResultReceived = HttpInboxRequest
      .matching(m -> m.requestLine().matches("POST /enrolments"))
      .contentParser(HttpInbox.jsonParser(EnrolmentResult.class))
      .deduplicateOn((_, result) -> valid(result.messageId()))
      .process(
          when("status == Accepted", result -> result.status() == EnrolmentStatus.ACCEPTED),
          Activate, PaymentToken, RoutedRequest::body, (_, result) -> entityId(result.tokenReference())
      )
      .process(
          when("status == Rejected", result -> result.status() == EnrolmentStatus.REJECTED),
          Reject, PaymentToken, (_, result) -> entityId(result.tokenReference())
      )
      .build("EnrolmentResultReceived", UUID.fromString("5f1c8b3e-7a2d-4c96-8e4b-1d9a6f3c2e70"));

  // docs/diagrams.md: a payment of the card payment template, requested by a request to the inbox. The template leaves
  // the inbox requests to the application.

  // The outboxes of the template that the payment of the example takes call back to the payment, as an application's
  // own do, while the others are those of DummyTransitions, which create no requests
  static final CardPayments CardPayments = new CardPayments(
      null,
      p -> AtMostOnceDispatcher.of(callingBack(OutboxRequestTypeIds.Authentication, p, PaymentEvent.AuthenticationResult.class, PaymentEvent.AuthorisationRequested), _ -> null),
      p -> reversibleDispatcher(OutboxRequestTypeIds.Preauthorisation, OutboxRequestTypeIds.PreauthorisationRollbackOnAccepted, OutboxRequestTypeIds.PreauthorisationRollbackOnUnknown, p),
      p -> AtMostOnceWithRollbackDispatcher.of(
          callingBack(OutboxRequestTypeIds.Authorisation, OutboxRequestTypeIds.AuthorisationRollbackOnAccepted, OutboxRequestTypeIds.AuthorisationRollbackOnUnknown, p),
          _ -> null,
          (_, _) -> Mono.empty()
      ),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.Capture, p)),
      p -> reversibleDispatcher(OutboxRequestTypeIds.Refund, OutboxRequestTypeIds.RefundRollbackOnAccepted, OutboxRequestTypeIds.RefundRollbackOnUnknown, p),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.CaptureRequestedTooLate, p)),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.FailedAuthentication, p)),
      s -> dispatcher(atLeastOnce(SettlementTransitions.OutboxRequestTypeIds.Reconciliation, s)),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.RolledBackAuthorisation, p)),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.RolledBackPreauthorisation, p)),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.ApprovedPreauthorisation, p)),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.FailedAuthorisation, p)),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.ApprovedAuthorisation, p)),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.DeclinedAuthorisation, p)),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.ApprovedCapture, p)),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.FailedRefund, p)),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.ApprovedRefund, p)),
      p -> dispatcher(atLeastOnce(OutboxRequestTypeIds.DeclinedRefund, p)),
      s -> dispatcher(atLeastOnce(SettlementTransitions.OutboxRequestTypeIds.ApprovedCutOff, s))
  );

  /// An outbox request of the template which triggers the event on the payment with its response when it is accepted
  private static <R> AtMostOnce<HttpRequest<DummyTransitions.Request>, Void> callingBack(Identifiable id, EntityType payment, Class<R> response, EventType<R, ?> onSuccess) {
    return HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.json(DummyTransitions.Request.class))
        .responsePayloadType(DataType.json(response))
        .forwarder(httpClient)
        .processType(payment)
        .contentParser(JsonResponseValidator.json(response))
        .onSuccess(onSuccess, HttpResponse::body)
        .isAccepted(_ -> true)
        .isRejected(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .build(id.name(), id.id());
  }

  /// The acquirer authorisation of the template, which triggers `Acquirer responded` on the payment with the response
  private static AtMostOnce<HttpRequest<DummyTransitions.Request>, HttpRequest<DummyTransitions.Request>> callingBack(
      Identifiable id,
      Identifiable rollbackOnAcceptedId,
      Identifiable rollbackOnUnknownId,
      EntityType payment
  ) {
    return HttpOutbox.atMostOnce()
        .requestPayloadType(DataType.json(DummyTransitions.Request.class))
        .responsePayloadType(DataType.json(com.github.thxmasj.backend.templates.cardpayment.AcquirerResponse.class))
        .forwarder(httpClient)
        .processType(payment)
        .contentParser(JsonResponseValidator.json(com.github.thxmasj.backend.templates.cardpayment.AcquirerResponse.class))
        .onSuccess(PaymentEvent.AcquirerResponded, HttpResponse::body)
        .isAccepted(_ -> true)
        .isRejected(_ -> false)
        .isRejectedByInvalidResponse(_ -> false)
        .rollbackOnAcceptedOutbox(DummyTransitions.atLeastOnce(rollbackOnAcceptedId, payment))
        .rollbackOnUnknownOutbox(DummyTransitions.atLeastOnce(rollbackOnUnknownId, payment))
        .build(id.name(), id.id());
  }

  static final HttpInboxRequest<PaymentEvent.Authorisation> PaymentRequest = HttpInboxRequest
      .matching(m -> m.requestLine().matches("POST /payments"))
      .contentParser(HttpInbox.jsonParser(PaymentEvent.Authorisation.class))
      .authorizer(bearerToken())
      .process(PaymentEvent.PaymentRequested, CardPayments.payment(), r -> tuple(r.body(), new byte[0]), newEntity())
      .build("PaymentRequest", UUID.fromString("6a1d4e8b-2c7f-4b93-a5e0-8f3c9d1b7e24"));

  /// The inbox of the payment request, with the entity types of the card payment template
  static final HttpInbox PaymentInbox = HttpInbox.of(List.of(PaymentRequest));

  // docs/outbox.md

  record Notification(String text) {}

  record Receipt(String id) {}

  static final AtLeastOnce<HttpRequest<Notification>> MerchantNotification = HttpOutbox.atLeastOnce()
      .requestPayloadType(DataType.json(Notification.class))
      .responsePayloadType(DataType.json(Receipt.class))
      .forwarder(httpClient)
      .inflightTimeout(Duration.ofSeconds(5))
      .contentParser(JsonResponseValidator.json(Receipt.class))
      .isAccepted(_ -> true)
      .isFailureTransient(response -> response.statusCode() >= 500)
      .isRejectedByInvalidResponse(d -> d.t1().statusCode() >= 400)
      .isFailureByInvalidResponseTransient(d -> d.t1().statusCode() >= 500)
      .isAttemptAvailable(retry -> retry.now().isBefore(retry.enqueueTime().plusDays(1)))
      .backoffAlgorithm(_ -> Duration.ofSeconds(30))
      .build("MerchantNotification", UUID.fromString("8b4f2e6a-1c7d-4a39-9e5b-3f6a8d2c1e07"));

  record AuthorisationRequest(String payment) {}

  record AcquirerResponse(boolean approved) {}

  record ReversalRequest(String authorisation) {}

  static final EntityType Payment = EntityType.of("Payment", UUID.fromString("c3a7e1f9-4b2d-4d68-a0e5-9b1f7c3d6a28"), Map::of);

  static final EventType<Void, Void> AuthorisationUnknown = EventType.of(
      "Authorisation unknown",
      UUID.fromString("1e6d9b3a-7f2c-4a85-b4e1-8c5a2f7d3b96")
  );

  static final EventType<AcquirerResponse, Void> AcquirerResponded = EventType.of(
      "Acquirer responded",
      UUID.fromString("a5f2c8e1-3d9b-4e47-8a6c-2b7e1d4f9c53"),
      DataType.json(AcquirerResponse.class),
      DataType.none()
  );

  static final EventType<AcquirerResponse, Void> AcquirerDeclined = EventType.of(
      "Acquirer declined",
      UUID.fromString("7d3b1f8a-5e2c-4c90-9b6d-4a1e8f2c7d65"),
      DataType.json(AcquirerResponse.class),
      DataType.none()
  );

  static final AtLeastOnce<HttpRequest<ReversalRequest>> Reversal = HttpOutbox.atLeastOnce()
      .requestPayloadType(DataType.json(ReversalRequest.class))
      .responsePayloadType(DataType.json(AcquirerResponse.class))
      .forwarder(httpClient)
      .inflightTimeout(Duration.ofSeconds(5))
      .contentParser(JsonResponseValidator.json(AcquirerResponse.class))
      .isAccepted(_ -> true)
      .isFailureTransient(response -> response.statusCode() >= 500)
      .isRejectedByInvalidResponse(d -> d.t1().statusCode() >= 400)
      .isFailureByInvalidResponseTransient(d -> d.t1().statusCode() >= 500)
      .isAttemptAvailable(retry -> retry.now().isBefore(retry.enqueueTime().plusDays(1)))
      .backoffAlgorithm(_ -> Duration.ofSeconds(30))
      .build("Reversal", UUID.fromString("f9c4a2e7-6b1d-4f53-8e9a-5c2d7b3f1a84"));

  static final AtMostOnce<HttpRequest<AuthorisationRequest>, HttpRequest<ReversalRequest>> Authorisation = HttpOutbox.atMostOnce()
      .requestPayloadType(DataType.json(AuthorisationRequest.class))
      .responsePayloadType(DataType.json(AcquirerResponse.class))
      .forwarder(httpClient)
      .processType(Payment)
      .onMissingResponse(AuthorisationUnknown)
      .contentParser(JsonResponseValidator.json(AcquirerResponse.class))
      .onSuccess(AcquirerResponded, HttpResponse::body)
      .onFailure(AcquirerDeclined, HttpResponse::body)
      .isAccepted(response -> response.body().approved())
      .isRejected(response -> !response.body().approved())
      .isRejectedByInvalidResponse(_ -> false)
      .rollbackOnAcceptedOutbox(Reversal)
      .rollbackOnUnknownOutbox(Reversal)
      .build("Authorisation", UUID.fromString("3d8a6f2c-9e1b-4a75-b3c8-7f4e2a9d1c66"));

}
