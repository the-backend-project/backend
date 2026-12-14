package com.github.thxmasj.backend.transport.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/// Chains checks of plain values, to show that a validation knows nothing of what it validates
public class ValidationTest {

  private static Validation<Integer, String> positive(int n) {
    return n > 0 ? Validation.valid(n) : Validation.refused("not positive");
  }

  @Test
  public void validValueIsCheckedFurtherAndMapped() {
    Validation<String, String> validation = Validation.<Integer, String>valid(2).then(ValidationTest::positive).map(n -> "#" + n);

    assertThat(validation.validValue()).isEqualTo("#2");
  }

  @Test
  public void firstCheckFailedDecides() {
    Validation<Integer, String> refused = Validation.<Integer, String>valid(-1).then(ValidationTest::positive).then(_ -> Validation.invalid("not reached"));
    Validation<Integer, String> invalid = Validation.<Integer, String>invalid("bad").then(ValidationTest::positive);

    assertThat(refused.refusal()).isEqualTo("not positive");
    assertThat(refused.isInvalid()).isFalse();
    assertThat(invalid.invalidReason()).isEqualTo("bad");
  }
}
