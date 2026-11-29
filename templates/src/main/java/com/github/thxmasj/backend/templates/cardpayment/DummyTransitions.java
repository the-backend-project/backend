package com.github.thxmasj.backend.templates.cardpayment;

import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.ApprovedAuthorisation;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.ApprovedCapture;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.ApprovedPreauthorisation;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.ApprovedRefund;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.Authentication;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.Authorisation;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.AuthorisationRollbackOnAccepted;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.AuthorisationRollbackOnUnknown;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.Capture;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.CaptureRequestedTooLate;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.DeclinedAuthorisation;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.DeclinedRefund;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.FailedAuthentication;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.FailedAuthorisation;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.FailedRefund;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.Preauthorisation;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.PreauthorisationRollbackOnAccepted;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.PreauthorisationRollbackOnUnknown;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.Refund;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.RefundRollbackOnAccepted;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.RefundRollbackOnUnknown;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.RolledBackAuthorisation;
import static com.github.thxmasj.backend.templates.cardpayment.PaymentTransitions.OutboxRequestTypeIds.RolledBackPreauthorisation;
import static com.github.thxmasj.backend.templates.cardpayment.SettlementTransitions.OutboxRequestTypeIds.ApprovedCutOff;
import static com.github.thxmasj.backend.templates.cardpayment.SettlementTransitions.OutboxRequestTypeIds.Reconciliation;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Identifiable;
import com.github.thxmasj.backend.http.outbox.AtLeastOnce;
import com.github.thxmasj.backend.http.outbox.AtLeastOnceDispatcher;
import com.github.thxmasj.backend.http.outbox.AtMostOnce;
import com.github.thxmasj.backend.http.outbox.AtMostOnceDispatcher;
import com.github.thxmasj.backend.http.outbox.AtMostOnceWithRollbackDispatcher;
import com.github.thxmasj.backend.http.outbox.HttpOutboxRequest;
import java.time.Duration;
import reactor.core.publisher.Mono;

public class DummyTransitions {

  /// The card payment template with dispatchers which create no request messages, e.g. to draw its diagrams
  public static CardPayments cardPayments() {
    return new CardPayments(
        null,
        p -> dispatcher(atMostOnce(Authentication, p)),
        p -> reversibleDispatcher(Preauthorisation, PreauthorisationRollbackOnAccepted, PreauthorisationRollbackOnUnknown, p),
        p -> reversibleDispatcher(Authorisation, AuthorisationRollbackOnAccepted, AuthorisationRollbackOnUnknown, p),
        p -> dispatcher(atLeastOnce(Capture, p)),
        p -> reversibleDispatcher(Refund, RefundRollbackOnAccepted, RefundRollbackOnUnknown, p),
        p -> dispatcher(atLeastOnce(CaptureRequestedTooLate, p)),
        p -> dispatcher(atLeastOnce(FailedAuthentication, p)),
        s -> dispatcher(atLeastOnce(Reconciliation, s)),
        p -> dispatcher(atLeastOnce(RolledBackAuthorisation, p)),
        p -> dispatcher(atLeastOnce(RolledBackPreauthorisation, p)),
        p -> dispatcher(atLeastOnce(ApprovedPreauthorisation, p)),
        p -> dispatcher(atLeastOnce(FailedAuthorisation, p)),
        p -> dispatcher(atLeastOnce(ApprovedAuthorisation, p)),
        p -> dispatcher(atLeastOnce(DeclinedAuthorisation, p)),
        p -> dispatcher(atLeastOnce(ApprovedCapture, p)),
        p -> dispatcher(atLeastOnce(FailedRefund, p)),
        p -> dispatcher(atLeastOnce(ApprovedRefund, p)),
        p -> dispatcher(atLeastOnce(DeclinedRefund, p)),
        s -> dispatcher(atLeastOnce(ApprovedCutOff, s))
    );
  }

  public record Request() {}
  public record Response() {}

  /// A dispatcher which creates no request messages, for outbox requests which are not exercised.
  public static <X> AtLeastOnceDispatcher<X, Request> dispatcher(AtLeastOnce<Request> outbox) {
    return AtLeastOnceDispatcher.of(outbox, _ -> null);
  }

  /// A dispatcher which creates no request messages, for outbox requests which are not exercised.
  public static <X> AtMostOnceDispatcher<X, Request> dispatcher(AtMostOnce<Request, Void> outbox) {
    return AtMostOnceDispatcher.of(outbox, _ -> null);
  }

  /// A dispatcher which creates no request messages, for outbox requests which are not exercised.
  public static <X, Y> AtMostOnceWithRollbackDispatcher<X, Request, Y> reversibleDispatcher(
      Identifiable id,
      Identifiable rollbackOnAcceptedId,
      Identifiable rollbackOnUnknownId,
      EntityType processModel
  ) {
    return AtMostOnceWithRollbackDispatcher.of(atMostOnce(id, rollbackOnAcceptedId, rollbackOnUnknownId, processModel), _ -> null, (_, _) -> Mono.empty());
  }

  public static AtMostOnce<Request, Void> atMostOnce(Identifiable id, EntityType processModel) {
    return HttpOutboxRequest.atMostOnce()
        .requestPayloadType(DataType.json(Request.class))
        .responsePayloadType(DataType.json(Response.class))
        .forwarder(null)
        .processModel(processModel)
        .contentParser(_ -> valid(null))
        .isAccepted(_ -> true)
        .isRejected(_ -> true)
        .isRejectedByInvalidResponse(_ -> true)
        .build(id.name(), id.id());
  }

  public static AtMostOnce<Request, Request> atMostOnce(
      Identifiable id,
      Identifiable rollbackOnAcceptedId,
      Identifiable rollbackOnUnknownId,
      EntityType processModel
  ) {
    return HttpOutboxRequest.atMostOnce()
        .requestPayloadType(DataType.json(Request.class))
        .responsePayloadType(DataType.json(Response.class))
        .forwarder(null)
        .processModel(processModel)
        .contentParser(_ -> valid(null))
        .isAccepted(_ -> true)
        .isRejected(_ -> true)
        .isRejectedByInvalidResponse(_ -> true)
        .rollbackOnAcceptedModel(DummyTransitions.atLeastOnce(rollbackOnAcceptedId, processModel))
        .rollbackOnUnknownModel(DummyTransitions.atLeastOnce(rollbackOnUnknownId, processModel))
        .build(id.name(), id.id());
  }

  public static AtLeastOnce<Request> atLeastOnce(Identifiable id, EntityType processModel) {
    return HttpOutboxRequest.atLeastOnce()
        .requestPayloadType(DataType.json(Request.class))
        .responsePayloadType(DataType.json(Response.class))
        .forwarder(null)
        .processModel(processModel)
        .contentParser(_ -> valid(null))
        .isAccepted(_ -> true)
        .isFailureTransient(_ -> true)
        .isRejectedByInvalidResponse(_ -> true)
        .isFailureByInvalidResponseTransient(_ -> true)
        .isAttemptAvailable(_ -> true)
        .backoffAlgorithm(_ -> Duration.ofSeconds(1))
        .build(id.name(), id.id());
  }

}
