package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.Validated;
import java.util.List;

/// Validates the messages an inbox request receives, whatever transport they come with: parses the body, claims the
/// message id, authorizes the message and routes it to the process of its body.
final class Validator {

  private Validator() {}

  /// Validates a message, which is routed to the first process whose content matches its body
  ///
  /// @param checks the checks of the inbox request, whose `routes` are its processes
  /// @throws IllegalArgumentException if the checks are those of a rollback, i.e. have no routes
  static <M, T, F> Validation<M, T, F> validate(Checks<M, T, F> checks, M message) {
    if (checks.routes() == null)
      throw new IllegalArgumentException("A rollback is validated with validateRollback");
    Validated<T> body = checks.contentParser().apply(message);
    if (body.isInvalid())
      return Validation.invalid("Invalid request body: " + body.invalidReason());
    T content = body.validValue();
    Validated<String> messageIdValue = checks.deduplicateOn() != null ? checks.deduplicateOn().apply(message, content) : null;
    if (messageIdValue != null && messageIdValue.isInvalid())
      return Validation.invalid("Unable to parse message id: " + messageIdValue.invalidReason());
    Authorization<F> authorization = authorize(checks, message, content);
    if (authorization != null && authorization.isRefused())
      return Validation.refused(authorization.refusal());
    int processIndex = process(checks.routes(), content);
    if (processIndex < 0)
      return Validation.invalid("No process for the content");
    Validated<? extends EntitySelector> selector = checks.routes().get(processIndex).selector().apply(message, content);
    if (selector.isInvalid())
      return Validation.invalid("Unable to parse process selector: " + selector.invalidReason());
    String clientId = authorization != null ? authorization.subject() : "N/A";
    // A message without a message id is not deduplicated, so each one is dispatched
    MessageId messageId = messageIdValue != null ? new MessageId(clientId, messageIdValue.validValue()) : null;
    return new Validation<>(
        null,
        null,
        new RoutedRequest<>(
            message,
            content,
            messageId,
            authorization != null ? authorization.subject() : null,
            selector.validValue()
        ),
        processIndex,
        oneTimeId(authorization),
        reused(authorization)
    );
  }

  /// Validates a rollback by its own content, authorizer and message id. The content is only used for that, so the
  /// routed rollback has no body.
  ///
  /// @param checks the checks of the rollback, whose `routes` must be null
  /// @throws IllegalArgumentException if the checks are those of a request, i.e. have routes
  static <M, R, F> Validation<M, R, F> validateRollback(Checks<M, R, F> checks, M message) {
    if (checks.routes() != null)
      throw new IllegalArgumentException("A request is validated with validate");
    Validated<R> body = checks.contentParser().apply(message);
    if (body.isInvalid())
      return Validation.invalid("Invalid request body: " + body.invalidReason());
    R content = body.validValue();
    Validated<String> messageIdValue = checks.deduplicateOn().apply(message, content);
    if (messageIdValue.isInvalid())
      return Validation.invalid("Unable to parse message id: " + messageIdValue.invalidReason());
    Authorization<F> authorization = authorize(checks, message, content);
    if (authorization != null && authorization.isRefused())
      return Validation.refused(authorization.refusal());
    String subject = authorization != null ? authorization.subject() : null;
    return new Validation<>(
        null,
        null,
        new RoutedRequest<>(
            message,
            null,
            new MessageId(subject != null ? subject : "N/A", messageIdValue.validValue()),
            subject,
            null
        ),
        -1,
        oneTimeId(authorization),
        reused(authorization)
    );
  }

  /// The authorization of the message by the authorizer of the checks, or null if they have none
  ///
  /// @throws IllegalStateException if the authorizer authorizes the message once, but doesn't say it may, so the inbox
  ///                               has no transition to claim the one-time id
  private static <M, T, F> Authorization<F> authorize(Checks<M, T, F> checks, M message, T content) {
    if (checks.authorizer() == null)
      return null;
    Authorization<F> authorization = checks.authorizer().apply(message, content);
    if (oneTimeId(authorization) != null && !Authorizer.authorizesOnce(checks.authorizer()))
      throw new IllegalStateException("The authorizer authorized a message once, but isn't an Authorizer which may, so the one-time id can't be claimed");
    return authorization;
  }

  private static String oneTimeId(Authorization<?> authorization) {
    return authorization instanceof Authorization.Authorized<?> authorized ? authorized.oneTimeId() : null;
  }

  private static <F> F reused(Authorization<F> authorization) {
    return authorization instanceof Authorization.Authorized<F> authorized ? authorized.reused() : null;
  }

  /// The index of the first process whose content matches the body, or -1 if none does
  private static <M, T> int process(List<Route<M, T>> routes, T content) {
    for (int i = 0; i < routes.size(); i++) {
      var predicate = routes.get(i).content();
      if (predicate == null || predicate.test(content))
        return i;
    }
    return -1;
  }
}
