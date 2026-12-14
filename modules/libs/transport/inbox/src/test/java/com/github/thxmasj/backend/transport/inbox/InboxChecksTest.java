package com.github.thxmasj.backend.transport.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.Validated;
import java.util.List;
import org.junit.jupiter.api.Test;

/// Validates messages that are plain strings, to show that the validation has nothing of a transport in it: a message is
/// `order:<number>`, its body the number, its message id the number, and it is authorized for the subject `alice`
public class InboxChecksTest {

  private static final EntitySelector NEW_ENTITY = null;

  private static Validated<Integer> parseBody(String message) {
    try {
      return Validated.valid(Integer.parseInt(message.substring("order:".length())));
    } catch (RuntimeException e) {
      return Validated.invalid("not a number");
    }
  }

  private static Route<String, Integer> route(java.util.function.Predicate<Integer> content) {
    return new Route<>(content, (_, _) -> Validated.valid(NEW_ENTITY));
  }

  private static Checks<String, Integer, String> checks(boolean dedupe, boolean authorize, List<Route<String, Integer>> routes) {
    return new Checks<>(
        InboxChecksTest::parseBody,
        dedupe ? (_, body) -> Validated.valid(String.valueOf(body)) : null,
        authorize ? (_, body) -> body < 0 ? Authorization.refused("negative") : Authorization.authorized("alice") : null,
        routes
    );
  }

  @Test
  public void routesToTheFirstProcessWhoseContentMatches() {
    var checks = checks(false, false, List.of(route(n -> n > 100), route(null)));

    Validation<Dispatch<String, Integer, String>, String> big = InboxChecks.request(checks).validate("order:101");
    Validation<Dispatch<String, Integer, String>, String> small = InboxChecks.request(checks).validate("order:7");

    assertThat(big.validValue().process()).isEqualTo(0);
    assertThat(big.validValue().routedRequest().body()).isEqualTo(101);
    assertThat(small.validValue().process()).isEqualTo(1);
  }

  @Test
  public void invalidBodyIsInvalid() {
    var validation = InboxChecks.request(checks(false, false, List.of(route(null)))).validate("order:x");

    assertThat(validation.isInvalid()).isTrue();
    assertThat(validation.invalidReason()).startsWith("Invalid request body");
  }

  @Test
  public void noProcessForContentIsInvalid() {
    var validation = InboxChecks.request(checks(false, false, List.of(route(n -> n > 100)))).validate("order:1");

    assertThat(validation.invalidReason()).isEqualTo("No process for the content");
  }

  @Test
  public void messageIdIsClaimedForTheAuthorizedSubject() {
    var validation = InboxChecks.request(checks(true, true, List.of(route(null)))).validate("order:42");

    assertThat(validation.validValue().routedRequest().messageId()).isEqualTo(new MessageId("alice", "42"));
    assertThat(validation.validValue().routedRequest().authorizedSubject()).isEqualTo("alice");
  }

  @Test
  public void withoutAuthorizerTheClientOfTheMessageIdIsNotAuthorized() {
    var validation = InboxChecks.request(checks(true, false, List.of(route(null)))).validate("order:42");

    assertThat(validation.validValue().routedRequest().messageId()).isEqualTo(new MessageId("N/A", "42"));
    assertThat(validation.validValue().routedRequest().authorizedSubject()).isNull();
  }

  @Test
  public void refusedMessageIsRefusedWithTheRefusalOfTheAuthorizer() {
    var validation = InboxChecks.request(checks(false, true, List.of(route(null)))).validate("order:-1");

    assertThat(validation.isRefused()).isTrue();
    assertThat(validation.refusal()).isEqualTo("negative");
  }

  @Test
  public void oneTimeIdOfTheAuthorizerIsToBeClaimed() {
    var checks = new Checks<String, Integer, String>(InboxChecksTest::parseBody, null, Authorizer.once((_, _) -> Authorization.authorizedOnce("alice", "proof-1", "reused")), List.of(route(null)));

    var validation = InboxChecks.request(checks).validate("order:42");

    assertThat(validation.validValue().oneTimeId()).isEqualTo(new OneTimeId<>("proof-1", "reused"));
    assertThat(validation.validValue().routedRequest().authorizedSubject()).isEqualTo("alice");
  }

  @Test
  public void withoutOneTimeIdNothingIsToBeClaimed() {
    var validation = InboxChecks.request(checks(false, true, List.of(route(null)))).validate("order:42");

    assertThat(validation.validValue().isAuthorizedOnce()).isFalse();
  }

  /// A rollback claims its one-time id, as a request does
  @Test
  public void oneTimeIdOfTheAuthorizerOfARollbackIsToBeClaimed() {
    var rollback = new Checks<String, Integer, String>(InboxChecksTest::parseBody, (_, body) -> Validated.valid(String.valueOf(body)), Authorizer.once((_, _) -> Authorization.authorizedOnce("alice", "proof-1", "reused")), null);

    var validation = InboxChecks.rollback(rollback).validate("order:42");

    assertThat(validation.validValue().oneTimeId()).isEqualTo(new OneTimeId<>("proof-1", "reused"));
  }

  /// An inbox request whose authorizer doesn't say it may authorize once has no transition to claim a one-time id, so
  /// a message authorized once by it fails rather than being let through unclaimed
  @Test
  public void oneTimeIdOfAnAuthorizerWhichMayNotGiveOneFails() {
    var checks = new Checks<String, Integer, String>(InboxChecksTest::parseBody, null, (_, _) -> Authorization.authorizedOnce("alice", "proof-1", "reused"), List.of(route(null)));
    var rollback = new Checks<String, Integer, String>(InboxChecksTest::parseBody, (_, body) -> Validated.valid(String.valueOf(body)), (_, _) -> Authorization.authorizedOnce("alice", "proof-1", "reused"), null);

    assertThatThrownBy(() -> InboxChecks.request(checks).validate("order:42")).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> InboxChecks.rollback(rollback).validate("order:42")).isInstanceOf(IllegalStateException.class);
  }

  @Test
  public void oneTimeIdNeedsTheRefusalOfItsReuse() {
    assertThatThrownBy(() -> new Authorization.Authorized<>("alice", "proof-1", null)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new Authorization.Authorized<>("alice", null, "reused")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  public void rollbackIsValidatedWithoutRoutes() {
    var rollback = new Checks<String, Integer, String>(InboxChecksTest::parseBody, (_, body) -> Validated.valid(String.valueOf(body)), (_, _) -> Authorization.authorized("alice"), null);

    var validation = InboxChecks.rollback(rollback).validate("order:42");

    assertThat(validation.validValue().routedRequest().body()).isNull();
    assertThat(validation.validValue().routedRequest().messageId()).isEqualTo(new MessageId("alice", "42"));
    assertThat(validation.validValue().process()).isEqualTo(-1);
  }

  @Test
  public void checksOfTheWrongKindAreRejected() {
    assertThatThrownBy(() -> InboxChecks.rollback(checks(true, false, List.of(route(null)))).validate("order:1"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> InboxChecks.request(new Checks<>(InboxChecksTest::parseBody, null, null, null)).validate("order:1"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
