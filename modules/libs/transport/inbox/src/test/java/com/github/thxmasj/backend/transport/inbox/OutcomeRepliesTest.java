package com.github.thxmasj.backend.transport.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.transport.inbox.Replies.Kind;
import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;

public class OutcomeRepliesTest {

  private final OutcomeReplies<String> replies = new OutcomeReplies<>(refusal -> "Refused: " + refusal);
  private final ZonedDateTime now = ZonedDateTime.now();

  @Test
  public void acceptedHasNoReason() {
    assertThat(replies.reply(Kind.Accepted, "Done", null, "c", now)).isEqualTo(Outcome.accepted());
  }

  @Test
  public void turnedDownIsRejected() {
    assertThat(replies.reply(Kind.Invalid, "Body is not JSON", null, "c", now)).isEqualTo(Outcome.rejected("Body is not JSON"));
    assertThat(replies.reply(Kind.Rejected, "Insufficient funds", null, "c", now)).isEqualTo(Outcome.rejected("Insufficient funds"));
    assertThat(replies.reply(Kind.Unrepeatable, null, null, "c", now))
        .isEqualTo(Outcome.rejected("The outcome of the first message can't be repeated, as it is masked"));
    assertThat(replies.refused("no token", "c", now)).isEqualTo(Outcome.rejected("Refused: no token"));
  }

  @Test
  public void refusalWithoutAReasonIsRejected() {
    assertThat(new OutcomeReplies<String>(_ -> null).refused("no token", "c", now)).isEqualTo(Outcome.rejected("Refused"));
  }

  @Test
  public void failedKeepsItsReason() {
    assertThat(replies.reply(Kind.Failed, "Store unavailable", null, "c", now)).isEqualTo(Outcome.failed("Store unavailable"));
  }

  @Test
  public void reasonDefaultsToTheKind() {
    assertThat(replies.reply(Kind.Rejected, null, null, "c", now)).isEqualTo(Outcome.rejected("Rejected"));
  }

  @Test
  public void storedAsJson() {
    var dataType = DataType.json(Outcome.class);
    for (var outcome : new Outcome[] {Outcome.accepted(), Outcome.rejected("No"), Outcome.failed("Down")})
      assertThat(dataType.unmarshal(dataType.marshal(outcome))).isEqualTo(outcome);
  }
}
