package com.github.thxmasj.backend.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.thxmasj.backend.mcp.TokenRefusals.Refusal;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

public class TokenRefusalsTest {

  private static final Instant refusedAt = Instant.parse("2026-12-01T12:00:00Z");
  private static final Refusal refusal = new Refusal(refusedAt);

  @Test
  public void aTokenIssuedAfterTheRefusalWithinTheWindowIsANewTokenRefused() {
    assertThat(refusal.newTokenRefused(refusedAt.plusSeconds(30), refusedAt.plusSeconds(40))).isTrue();
  }

  @Test
  public void aTokenIssuedBeforeTheRefusalIsTheOneRefused() {
    assertThat(refusal.newTokenRefused(refusedAt.minusSeconds(30), refusedAt.plusSeconds(40))).isFalse();
  }

  @Test
  public void aTokenIssuedInTheSecondOfTheRefusalIsANewOne() {
    // The iat has whole seconds, the time of the refusal milliseconds
    var refusal = new Refusal(refusedAt.plusMillis(600));
    assertThat(refusal.newTokenRefused(refusedAt, refusedAt.plusSeconds(1))).isTrue();
  }

  @Test
  public void aTokenIssuedByAnAuthorizationServerWhoseClockIsBehindIsANewOne() {
    assertThat(refusal.newTokenRefused(refusedAt.minus(TokenRefusals.skew).plusSeconds(1), refusedAt.plusSeconds(1))).isTrue();
    assertThat(refusal.newTokenRefused(refusedAt.minus(TokenRefusals.skew), refusedAt.plusSeconds(1))).isFalse();
  }

  @Test
  public void aTokenWithoutAnIssueTimeCantBeToldFromANewOne() {
    assertThat(refusal.newTokenRefused(null, refusedAt.plusSeconds(40))).isTrue();
  }

  @Test
  public void afterTheWindowTheClientIsAskedForANewTokenAgain() {
    Instant afterWindow = refusedAt.plus(TokenRefusals.window).plus(Duration.ofSeconds(1));
    assertThat(refusal.newTokenRefused(refusedAt.plusSeconds(30), afterWindow)).isFalse();
    assertThat(refusal.newTokenRefused(null, afterWindow)).isFalse();
  }

}
