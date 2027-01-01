package com.github.thxmasj.backend.mcp;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EntitySelector.CreationMode.CreateIfNotExists;
import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.Tuples.tuple;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.IdEntityType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.http.inbox.AccessToken;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/// When the MCP server last asked an agent for a new token, as the authorization server refused its token with
/// `invalid_grant`: of every client and subject, an entity of its own, `McpTokenRefusals`, which is stored, as the
/// tool call which asks for the new token and the one which comes with it are calls of their own, possibly to another
/// instance of the MCP server.
///
/// An authorization server answers `invalid_grant` both of a token which is invalid, expired or revoked (RFC 6749
/// section 5.2) and, some of them, of a token their policy refuses, e.g. of an actor it doesn't allow, which a new token
/// doesn't change. If the agent's token refused was issued after the client was asked for a new one, within [#window],
/// a new token didn't help, so the client isn't asked for another, which it would get again and again.
///
/// A refusal is recorded once a window: the refusals within it, e.g. of calls in flight with the old token, are not
/// recorded, so that the time the client was asked stays the one the new token is compared with, and an agent whose
/// tokens are refused again and again stores one refusal every window at most.
final class TokenRefusals {

  /// How long after the client was asked for a new token a refusal of a token issued since is taken as one a new token
  /// doesn't help: long enough for the client to get one, also if the user signs in again. After it, the client is
  /// asked for a new token again, e.g. for one revoked since.
  static final Duration window = Duration.ofMinutes(10);
  /// How much earlier than the refusal a token may be issued and still be taken as a new one: the `iat` of a token has
  /// whole seconds of the authorization server's clock, which may be behind the MCP server's, and a client may get its
  /// new token within a second of the challenge
  static final Duration skew = Duration.ofSeconds(10);

  enum States implements State {
    Recorded
  }

  /// The agent of a token: the client and the user it acts for
  ///
  /// @param clientId the `client_id` of the agent's token
  /// @param subject  the `sub` of the agent's token
  record Agent(String clientId, String subject) {

    /// The agent of a token. The client id is never null, as the verifier refuses a token without a `client_id`, so
    /// that the refusals of the clients of a user are told apart.
    static Agent of(AccessToken token) {
      return new Agent(token.clientId(), token.subject());
    }

    /// The id the refusals of the agent are found by: the SHA-256 of the client id and the subject, in hex, of a size
    /// an id event takes, whatever the size of the claims, e.g. of a client id which is the URL of a client ID metadata
    /// document
    String id() {
      try {
        byte[] digest = MessageDigest.getInstance("SHA-256")
            .digest((clientId + "\n" + subject).getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }

  }

  /// The client asked for a new token
  ///
  /// @param refusedAt when the authorization server's refusal was answered with the challenge, the first of the window
  record Refusal(Instant refusedAt) {

    /// Whether the client was asked for a new token within the window before the time
    boolean isWithinWindow(Instant now) {
      return now.isBefore(refusedAt.plus(window));
    }

    /// Whether a new token, issued after the client was asked for it, didn't help: the token refused was issued after
    /// the refusal, allowing for the [#skew], within the window, or has no `iat`, so that it can't be told from a new
    /// one
    boolean newTokenRefused(Instant issuedAt, Instant now) {
      return isWithinWindow(now)
          && (issuedAt == null || issuedAt.isAfter(refusedAt.truncatedTo(ChronoUnit.SECONDS).minus(skew)));
    }

  }

  /// The id of the agent of the refusals claimed (see [Agent#id()]), by which they are found
  static final EventType<String, String> AgentClaimed = EventType.of(
      "Agent claimed",
      UUID.fromString("b3f1c8a4-6d2e-4f97-8a05-2e7c9d1b4f36"),
      DataType.string()
  );
  /// The client was asked for a new token, which is recorded unless it was asked within the window before. It is never
  /// an event of its own, as the transition takes one of its outcomes instead.
  static final EventType.NotStored<Agent, Agent> TokenRefused = EventType.notStored(
      "Token refused",
      UUID.fromString("8b2e6d4a-1f7c-4a93-b5e8-6c0d3f9a2e71"),
      DataType.json(Agent.class)
  );
  /// The client was asked for a new token, the first time within the window
  static final EventType<Agent, Refusal> TokenRefusalRecorded = EventType.of(
      "Token refusal recorded",
      UUID.fromString("e6a2d9f1-3b7c-4e58-9d14-7f0b2c8e5a63"),
      DataType.json(Agent.class),
      DataType.json(Refusal.class)
  );
  /// The client was asked for a new token again within the window, which isn't recorded, as the first time is the one
  /// the new token is compared with
  static final EventType.NotStored<Agent, Refusal> TokenRefusalRepeated = EventType.notStored(
      "Token refusal repeated",
      UUID.fromString("3d9a5f1e-7c2b-4e86-a0d4-9b6e1c8f5a37"),
      DataType.json(Agent.class),
      DataType.json(Refusal.class)
  );
  /// The last time the client was asked for a new token read, for a tool call to decide whether to ask for another
  static final EventType.NotStored<Void, Refusal> TokenRefusalsLookedUp = EventType.notStored(
      "Token refusals looked up",
      UUID.fromString("4c8e1f5a-9b3d-4a26-b7e0-5d2f8a6c1e94"),
      DataType.none(),
      DataType.json(Refusal.class)
  );

  /// The ids of the refusals, their agents
  static final IdEntityType Ids = IdEntityType.of(
      "McpIds",
      UUID.fromString("7a5d3b9e-1f4c-4e82-a6d7-3c9e5b1f8a20"),
      AgentClaimed
  );

  static final EntityType entityType = EntityType.of(
      "McpTokenRefusals",
      UUID.fromString("2e9b6f3c-8a1d-4d75-b4e2-9f6c3a8d1b57"),
      TokenRefusals::transitions
  );

  private TokenRefusals() {}

  /// The first refusal of the agent, which claims the agent. If two tool calls of an agent record its first refusal at
  /// once, the second finds the agent claimed, and its refusal is stored without it, so that the first one's is found.
  private static TransitionModel<Agent, Refusal> firstRecorded() {
    return onEvent(TokenRefusalRecorded).to(States.Recorded)
        .assemble(c -> tuple(c.input(), c.entityId(), c.timestamp().toInstant()))
        .trigger(AgentClaimed).with(d -> d.t1().id()).on(Ids).identifiedBy(d -> entityId(d.t2(), CreateIfNotExists))
        .output(d -> new Refusal(d.t1().t3()));
  }

  private static Map<State, List<TransitionModel<?, ?>>> transitions() {
    return Map.of(
        Begin, List.of(
            onEvent(TokenRefused).to(States.Recorded)
                .assembleInput()
                .otherwise(firstRecorded(), agent -> agent)
        ),
        States.Recorded, List.of(
            onEvent(TokenRefused).toSelf()
                .assemble(c -> tuple(c.input(), c.log().last(TokenRefusalRecorded), c.timestamp().toInstant()))
                .when(d -> d.t2().isWithinWindow(d.t3())).then(
                    onEvent(TokenRefusalRepeated).toSelf()
                        .assemble(c -> c.log().last(TokenRefusalRecorded))
                        .output(refusal -> refusal),
                    d -> d.t1()
                )
                .otherwise(
                    onEvent(TokenRefusalRecorded).toSelf()
                        .assemble(c -> c.timestamp().toInstant())
                        .output(Refusal::new),
                    d -> d.t1()
                ),
            onEvent(TokenRefusalsLookedUp).toSelf()
                .assemble((_, log) -> log.last(TokenRefusalRecorded))
                .output(d -> d)
        )
    );
  }

}
