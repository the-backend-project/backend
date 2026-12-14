package com.github.thxmasj.backend.transport.inbox;

import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.Validated;
import java.util.List;

/// The validators of the messages an inbox request receives, whatever transport they come with: they parse the body,
/// give the message id, authorize the message and route it to the process of its body, in that order, and the first
/// check a message fails decides the validation.
final class InboxChecks {

  private InboxChecks() {}

  /// The validator of the requests, which routes a request to the first process whose content matches its body
  ///
  /// @param checks the checks of the inbox request, whose `routes` are its processes
  /// @throws IllegalArgumentException if the checks are those of a rollback, i.e. have no routes
  static <M, T, F> Validator<M, Dispatch<M, T, F>, F> request(Checks<M, T, F> checks) {
    if (checks.routes() == null)
      throw new IllegalArgumentException("The checks of a rollback have a validator of their own");
    return message -> body(checks, message).<Dispatch<M, T, F>>then(content ->
        messageId(checks, message, content).<Dispatch<M, T, F>>then(messageId ->
            authorize(checks, message, content).<Dispatch<M, T, F>>then(authorized ->
                InboxChecks.<M, T, F>process(checks.routes(), content).<Dispatch<M, T, F>>then(process ->
                    InboxChecks.<M, T, F>selector(checks.routes().get(process), message, content).<Dispatch<M, T, F>>map(selector -> {
                      String subject = authorized != null ? authorized.subject() : null;
                      return new Dispatch<>(
                          new RoutedRequest<>(
                              message,
                              content,
                              // A message without a message id is not deduplicated, so each one is dispatched
                              messageId != null ? new MessageId(subject != null ? subject : "N/A", messageId) : null,
                              subject,
                              selector
                          ),
                          process,
                          oneTimeId(authorized)
                      );
                    })
                )
            )
        )
    );
  }

  /// The validator of the rollbacks, by their own content, authorizer and message id. The content is only used for
  /// that, so the routed rollback has no body.
  ///
  /// @param checks the checks of the rollback, whose `routes` must be null
  /// @throws IllegalArgumentException if the checks are those of a request, i.e. have routes
  static <M, R, F> Validator<M, Dispatch<M, ?, F>, F> rollback(Checks<M, R, F> checks) {
    if (checks.routes() != null)
      throw new IllegalArgumentException("The checks of a request have a validator of their own");
    return message -> body(checks, message).<Dispatch<M, ?, F>>then(content ->
        messageId(checks, message, content).<Dispatch<M, ?, F>>then(messageId ->
            authorize(checks, message, content).<Dispatch<M, ?, F>>map(authorized -> {
              String subject = authorized != null ? authorized.subject() : null;
              return new Dispatch<M, R, F>(
                  new RoutedRequest<>(message, null, new MessageId(subject != null ? subject : "N/A", messageId), subject, null),
                  -1,
                  oneTimeId(authorized)
              );
            })
        )
    );
  }

  private static <M, T, F> Validation<T, F> body(Checks<M, T, F> checks, M message) {
    return of(checks.contentParser().apply(message), "Invalid request body: ");
  }

  /// The message id, or null if the checks have none
  private static <M, T, F> Validation<String, F> messageId(Checks<M, T, F> checks, M message, T content) {
    return checks.deduplicateOn() != null ?
        of(checks.deduplicateOn().apply(message, content), "Unable to parse message id: ") :
        Validation.valid(null);
  }

  /// The authorization of the message, refused if the authorizer refuses it, or null if the checks have no authorizer
  ///
  /// @throws IllegalStateException if the authorizer authorizes the message once, but doesn't say it may, so the inbox
  ///                               has no transition to claim the one-time id
  private static <M, T, F> Validation<Authorization.Authorized<F>, F> authorize(Checks<M, T, F> checks, M message, T content) {
    if (checks.authorizer() == null)
      return Validation.valid(null);
    return switch (checks.authorizer().apply(message, content)) {
      case Authorization.Refused<F> refused -> Validation.refused(refused.refusal());
      case Authorization.Authorized<F> authorized -> {
        if (authorized.isOnce() && !Authorizer.authorizesOnce(checks.authorizer()))
          throw new IllegalStateException("The authorizer authorized a message once, but isn't an Authorizer which may, so the one-time id can't be claimed");
        yield Validation.valid(authorized);
      }
    };
  }

  /// The index of the first process whose content matches the body
  private static <M, T, F> Validation<Integer, F> process(List<Route<M, T>> routes, T content) {
    for (int i = 0; i < routes.size(); i++) {
      var predicate = routes.get(i).content();
      if (predicate == null || predicate.test(content))
        return Validation.valid(i);
    }
    return Validation.invalid("No process for the content");
  }

  private static <M, T, F> Validation<EntitySelector, F> selector(Route<M, T> route, M message, T content) {
    return of(route.selector().apply(message, content), "Unable to parse process selector: ");
  }

  /// The one-time id the message is authorized by, or null if it isn't authorized once
  private static <F> OneTimeId<F> oneTimeId(Authorization.Authorized<F> authorized) {
    return authorized != null && authorized.isOnce() ? new OneTimeId<>(authorized.oneTimeId(), authorized.reused()) : null;
  }

  private static <V, F> Validation<V, F> of(Validated<? extends V> validated, String invalid) {
    return validated.isInvalid() ? Validation.invalid(invalid + validated.invalidReason()) : Validation.valid(validated.validValue());
  }
}
