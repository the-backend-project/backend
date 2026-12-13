package com.github.thxmasj.backend.transport.inbox;

import static java.util.Objects.requireNonNull;

import com.github.thxmasj.backend.core.EventReference;
import java.time.ZonedDateTime;
import java.util.function.Function;

/// The replies of a transport with no replies to send, e.g. a message broker, which are the outcomes of its messages:
/// it acknowledges a message whose outcome is accepted or rejected, and receives it again if it failed. The outcomes
/// are stored as the replies, e.g. with `DataType.json(Outcome.class)`, so a repeated message gets the outcome of the
/// first one.
///
/// @param <F> the refusal of an unauthorized message
public final class OutcomeReplies<F> implements Replies<Outcome, F> {

  /// The reason of the rejection of a repeated message whose first outcome can't be repeated
  private static final String UNREPEATABLE = "The outcome of the first message can't be repeated, as it is masked";

  private final Function<F, String> refusalReason;

  /// @param refusalReason gives the reason of the rejection of a message refused by its authorizer, or null if the
  ///                      refusal has none
  public OutcomeReplies(Function<F, String> refusalReason) {
    this.refusalReason = requireNonNull(refusalReason, "refusalReason");
  }

  /// A message the application accepted is accepted, one it failed to process failed, and the rest, which the inbox
  /// or the application turned down, are rejected
  @Override
  public Outcome reply(Kind kind, String detail, EventReference reference, String correlationId, ZonedDateTime timestamp) {
    String reason = detail != null ? detail : kind.name();
    return switch (kind) {
      case Accepted -> Outcome.accepted();
      case Invalid, Rejected -> Outcome.rejected(reason);
      case Unrepeatable -> Outcome.rejected(UNREPEATABLE);
      case Failed -> Outcome.failed(reason);
    };
  }

  /// A refused message is rejected, with the reason of the refusal, or `Refused` if it has none
  @Override
  public Outcome refused(F refusal, String correlationId, ZonedDateTime timestamp) {
    String reason = refusalReason.apply(refusal);
    return Outcome.rejected(reason != null ? reason : "Refused");
  }
}
