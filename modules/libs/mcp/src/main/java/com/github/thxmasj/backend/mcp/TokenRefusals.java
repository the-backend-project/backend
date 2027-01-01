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
import java.time.Duration;
import java.time.Instant;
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
/// doesn't change. If the agent's token refused was issued after the client was last asked for a new one, within
/// [#window], a new token didn't help, so the client isn't asked for another, which it would get again and again.
final class TokenRefusals {

  /// How long after the client was asked for a new token a refusal of a token issued since is taken as one a new token
  /// doesn't help: long enough for the client to get one, also if the user signs in again. After it, the client is
  /// asked for a new token again, e.g. for one revoked since.
  static final Duration window = Duration.ofMinutes(10);

  enum States implements State {
    Recorded
  }

  /// The agent of a token: the client and the user it acts for
  ///
  /// @param clientId the `client_id` of the agent's token
  /// @param subject  the `sub` of the agent's token
  record Agent(String clientId, String subject) {}

  /// The client asked for a new token
  ///
  /// @param refusedAt when the authorization server's refusal was answered with the challenge
  record Refusal(Instant refusedAt) {

    /// Whether a new token, issued after the client was asked for it, didn't help: the token refused was issued after
    /// the refusal, within the window, or has no `iat`, so that it can't be told from a new one
    boolean newTokenRefused(Instant issuedAt, Instant now) {
      return now.isBefore(refusedAt.plus(window)) && (issuedAt == null || issuedAt.isAfter(refusedAt));
    }

  }

  /// The agent of the refusals claimed, by which they are found
  static final EventType<Agent, Agent> AgentClaimed = EventType.of(
      "Agent claimed",
      UUID.fromString("b3f1c8a4-6d2e-4f97-8a05-2e7c9d1b4f36"),
      DataType.json(Agent.class)
  );
  /// The client was asked for a new token
  static final EventType<Agent, Refusal> TokenRefusalRecorded = EventType.of(
      "Token refusal recorded",
      UUID.fromString("e6a2d9f1-3b7c-4e58-9d14-7f0b2c8e5a63"),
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

  private static Map<State, List<TransitionModel<?, ?>>> transitions() {
    return Map.of(
        Begin, List.of(
            // If two tool calls of an agent record its first refusal at once, the second finds the agent claimed, and its
            // refusal is stored without it, so that the first one's is found
            onEvent(TokenRefusalRecorded).to(States.Recorded)
                .assemble(c -> tuple(c.input(), c.entityId(), c.timestamp().toInstant()))
                .trigger(AgentClaimed).with(d -> d.t1()).on(Ids).identifiedBy(d -> entityId(d.t2(), CreateIfNotExists))
                .output(d -> new Refusal(d.t1().t3()))
        ),
        States.Recorded, List.of(
            onEvent(TokenRefusalRecorded).toSelf()
                .assemble(c -> c.timestamp().toInstant())
                .output(Refusal::new),
            onEvent(TokenRefusalsLookedUp).toSelf()
                .assemble((_, log) -> log.last(TokenRefusalRecorded))
                .output(d -> d)
        )
    );
  }

}
