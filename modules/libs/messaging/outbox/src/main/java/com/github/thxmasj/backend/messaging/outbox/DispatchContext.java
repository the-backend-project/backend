package com.github.thxmasj.backend.messaging.outbox;

import com.github.thxmasj.backend.core.TransitionModelBuilder.TransitionContext;
import java.time.ZonedDateTime;
import java.util.UUID;

/// The context which a request is dispatched in, for the creators of messages which depend on it. It is assembled in
/// the assemble step of the transition dispatching the request, see [#of(TransitionContext)].
///
/// @param processId     the id of the process dispatching the request
/// @param correlationId the correlation id of the transition dispatching the request
/// @param timestamp     the timestamp of the transition dispatching the request
/// @param eventNumber   the number of the event of the transition dispatching the request, in the event log of the
///                      process. It grows with every transition of the process, so a message which carries it, e.g. in
///                      a header, tells a consumer which needs the messages of a process in order where it belongs, as
///                      an outbox doesn't keep their order: a message which is sent again may overtake one dispatched
///                      after it.
public record DispatchContext(UUID processId, String correlationId, ZonedDateTime timestamp, int eventNumber) {

  /// The context of a request dispatched by the transition of the given context.
  public static DispatchContext of(TransitionContext<?> context) {
    return new DispatchContext(
        context.log().entityId(),
        context.correlationId(),
        context.timestamp(),
        context.eventReference().eventNumber()
    );
  }

}
