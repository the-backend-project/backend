package com.github.thxmasj.backend.templates.cardpayment;

import com.github.thxmasj.backend.templates.cardpayment.PaymentEvent.AuthenticationResult;
import com.github.thxmasj.backend.templates.cardpayment.PaymentEvent.Authorisation;
import com.github.thxmasj.backend.templates.cardpayment.PaymentEvent.Capture;
import com.github.thxmasj.backend.templates.cardpayment.PaymentEvent.FailedAuthenticationResult;
import com.github.thxmasj.backend.templates.cardpayment.PaymentEvent.Merchant;
import com.github.thxmasj.backend.templates.cardpayment.PaymentEvent.PaymentToken;

/// A notification to the acquirer of a payment that was turned down before it reached the acquirer as an operation.
/// The payments send them all through one outbox request, the acquirer notifications, as they go to the same receiver
/// with the same delivery semantics and call nothing back; the kind of notification is the kind of this data, which the
/// dispatcher creates the message from, e.g. with a `switch` over the kinds. The operations themselves, such as the
/// authorisation or a refund, have outbox requests of their own, as they call their outcomes back to the payment.
public sealed interface AcquirerNotification {

  /// The payment the notification is about
  Authorisation authorisation();

  /// The merchant the payment is made to
  Merchant merchant();

  /// The authentication of the payer failed, as the authentication or the payment token was invalid
  record FailedAuthentication(
      Authorisation authorisation,
      Merchant merchant,
      FailedAuthenticationResult authenticationResult,
      PaymentToken paymentToken
  ) implements AcquirerNotification {}

  /// The capture of a preauthorised payment came after the authorisation expired, and was declined
  record CaptureRequestedTooLate(
      Authorisation authorisation,
      Merchant merchant,
      AuthenticationResult authenticationResult,
      Capture capture,
      PaymentToken paymentToken
  ) implements AcquirerNotification {}

}
