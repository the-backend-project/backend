package com.github.thxmasj.backend.templates.cardpayment;

import com.github.thxmasj.backend.templates.cardpayment.PaymentEvent.Authorisation;
import com.github.thxmasj.backend.templates.cardpayment.PaymentEvent.Merchant;
import com.github.thxmasj.backend.templates.cardpayment.PaymentEvent.Refund;
import com.github.thxmasj.backend.templates.cardpayment.PaymentEvent.ReversalData;

/// A notification to the merchant of the outcome of an operation on a payment. The payments send them all through one
/// outbox request, the merchant notifications, as they go to the same receiver with the same delivery semantics; the
/// kind of notification is the kind of this data, which the dispatcher creates the message from, e.g. with a `switch`
/// over the kinds.
public sealed interface MerchantNotification {

  /// The merchant the notification is sent to
  Merchant merchant();

  /// The acquirer approved the authorisation of a payment with automatic capture
  record ApprovedAuthorisation(
      Authorisation authorisation,
      Merchant merchant,
      BatchNumber batchNumber,
      AcquirerResponse acquirerResponse
  ) implements MerchantNotification {}

  /// The acquirer declined the authorisation or preauthorisation of a payment
  record DeclinedAuthorisation(
      Authorisation authorisation,
      Merchant merchant,
      AcquirerResponse acquirerResponse
  ) implements MerchantNotification {}

  /// The authorisation or preauthorisation of a payment failed: it wasn't sent, or the acquirer's reply was invalid
  record FailedAuthorisation(Authorisation authorisation, Merchant merchant) implements MerchantNotification {}

  /// The acquirer approved the preauthorisation of a payment
  record ApprovedPreauthorisation(
      Authorisation authorisation,
      Merchant merchant,
      AcquirerResponse acquirerResponse
  ) implements MerchantNotification {}

  /// The authorisation of a payment was rolled back
  record RolledBackAuthorisation(
      ReversalData reversal,
      Merchant merchant,
      BatchNumber batchNumber
  ) implements MerchantNotification {}

  /// The preauthorisation of a payment was rolled back
  record RolledBackPreauthorisation(ReversalData reversal, Merchant merchant) implements MerchantNotification {}

  /// The acquirer approved the capture of a preauthorised payment
  record ApprovedCapture(
      Authorisation authorisation,
      Merchant merchant,
      BatchNumber batchNumber,
      AcquirerResponse acquirerResponse
  ) implements MerchantNotification {}

  /// The acquirer approved a refund of a payment
  record ApprovedRefund(
      Authorisation authorisation,
      Merchant merchant,
      AcquirerResponse acquirerResponse,
      BatchNumber batchNumber,
      Refund refund
  ) implements MerchantNotification {}

  /// The acquirer declined a refund of a payment
  record DeclinedRefund(
      Authorisation authorisation,
      Merchant merchant,
      AcquirerResponse acquirerResponse
  ) implements MerchantNotification {}

  /// A refund of a payment failed: it wasn't sent, or the acquirer's reply was invalid
  record FailedRefund(Authorisation authorisation, Merchant merchant) implements MerchantNotification {}

}
