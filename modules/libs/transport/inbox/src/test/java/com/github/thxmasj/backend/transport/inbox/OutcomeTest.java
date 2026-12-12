package com.github.thxmasj.backend.transport.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.transport.inbox.Outcome.Status;
import org.junit.jupiter.api.Test;

public class OutcomeTest {

  @Test
  public void acceptedHasNoReason() {
    assertThat(Outcome.accepted()).isEqualTo(new Outcome(Status.Accepted, null));
  }

  @Test
  public void rejectedAndFailedHaveAReason() {
    assertThat(Outcome.rejected("Body is not JSON").reason()).isEqualTo("Body is not JSON");
    assertThat(Outcome.failed("Store unavailable").status()).isEqualTo(Status.Failed);
    assertThatThrownBy(() -> Outcome.rejected(null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> new Outcome(Status.Accepted, "reason")).isInstanceOf(IllegalArgumentException.class);
  }
}
