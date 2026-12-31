package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.http.HttpRequest.Method.DELETE;
import static com.github.thxmasj.backend.http.HttpRequest.Method.GET;
import static com.github.thxmasj.backend.http.HttpRequest.Method.POST;
import static com.github.thxmasj.backend.http.HttpRequest.Method.PUT;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.newEntity;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.parseEntityId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.pathEntityId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.pathMessageId;
import static com.github.thxmasj.backend.http.inbox.HttpInboxRequest.when;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.inbox.HttpInboxRequest.Rollback;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Authorization;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Content;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Endpoint;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Entity;
import com.github.thxmasj.backend.http.inbox.RequestDescription.Value;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/// Inbox requests matched by a method and a path template, and what they tell a client about their requests
public class HttpInboxRequestDescriptionTest {

  record Order(String item, int quantity) {}

  record Change(String status) {}

  static final EventType<Order, Order> OrderPlaced = EventType.of("Order placed", UUID.fromString("5b0c6f0e-2a8d-4c1e-9f37-6d4a2b8e1c01"), DataType.json(Order.class));
  static final EventType<Order, Order> OrderChanged = EventType.of("Order changed", UUID.fromString("5b0c6f0e-2a8d-4c1e-9f37-6d4a2b8e1c02"), DataType.json(Order.class));
  static final EventType<Void, Void> OrderCancelled = EventType.of("Order cancelled", UUID.fromString("5b0c6f0e-2a8d-4c1e-9f37-6d4a2b8e1c03"));

  static final EntityType Orders = EntityType.of("Order", UUID.fromString("5b0c6f0e-2a8d-4c1e-9f37-6d4a2b8e1c04"), Map::<State, List<TransitionModel<?, ?>>>of);

  /// A JWK set of a key of the issuer, which the descriptions never use to verify a token
  private static String issuerKeys() {
    try {
      return new JWKSet(new RSAKeyGenerator(2048).keyID("key").generate()).toPublicJWKSet().toString();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  private static HttpRequest<byte[]> request(Method method, String uri) {
    return new HttpRequest<>(method, URI.create(uri), Headers.none(), null);
  }

  @Test
  public void matchesTheMethodAndEachSegmentOfThePath() {
    var request = HttpInboxRequest.matching(PUT, "/orders/{orderId}/changes/{changeId}")
        .noContent()
        .process(OrderCancelled, Orders, newEntity())
        .build("ChangeOrder", UUID.randomUUID());

    assertThat(request.matches(request(PUT, "/orders/1/changes/2"))).isTrue();
    assertThat(request.matches(request(PUT, "/orders/1/changes/2?dryRun=true"))).isTrue();
    assertThat(request.matches(request(PUT, "/orders/a%2Fb/changes/2"))).isTrue();
    assertThat(request.matches(request(PUT, "http://localhost:8080/orders/1/changes/2"))).isTrue();
    assertThat(request.matches(request(POST, "/orders/1/changes/2"))).isFalse();
    assertThat(request.matches(request(PUT, "/orders/1/changes/2/"))).isFalse();
    assertThat(request.matches(request(PUT, "/orders//changes/2"))).isFalse();
    assertThat(request.matches(request(PUT, "/orders/1/changes"))).isFalse();
    assertThat(request.matches(request(PUT, "/api/orders/1/changes/2"))).isFalse();
    assertThat(request.matches(request(PUT, "/orders/1/edits/2"))).isFalse();
  }

  @Test
  public void describesTheEndpointContentIdsAndProcesses() {
    var request = HttpInboxRequest.matching(PUT, "/orders/{orderId}/changes/{changeId}")
        .contentParser(HttpInbox.jsonParser(Order.class, false))
        .deduplicateOn(pathMessageId("changeId"))
        .process(when("quantity == 0", o -> o.quantity() == 0), OrderCancelled, Orders, pathEntityId("orderId"))
        .process(OrderChanged, Orders, r -> r.body(), pathEntityId("orderId"))
        .rollback(Rollback.matching(DELETE, "/orders/{orderId}/changes/{changeId}")
            .noContent()
            .deduplicateOn(pathMessageId("changeId")))
        .build("ChangeOrder", UUID.randomUUID());

    var endpoint = new Endpoint(PUT, "/orders/{orderId}/changes/{changeId}", List.of("orderId", "changeId"));
    var orderId = new Entity.Existing(new Value.PathParameter("orderId"));
    assertThat(request.description()).contains(new RequestDescription(
        "ChangeOrder",
        endpoint,
        new Content.Json(Order.class, false),
        Optional.of(new Value.PathParameter("changeId")),
        new Authorization.None(),
        List.of(
            new RequestDescription.Process(Optional.of("quantity == 0"), OrderCancelled, Orders, orderId),
            new RequestDescription.Process(Optional.empty(), OrderChanged, Orders, orderId)
        ),
        Optional.of(new RequestDescription.Rollback(
            new Endpoint(DELETE, "/orders/{orderId}/changes/{changeId}", List.of("orderId", "changeId")),
            new Content.None(),
            new Value.PathParameter("changeId"),
            new Authorization.None()
        ))
    ));
  }

  @Test
  public void describesTheScopesOfTheAccessTokensOfTheRequestAndItsRollback() {
    var verifier = new AccessTokenVerifier(issuerKeys(), URI.create("https://idp.example.com"), null, Clock.systemUTC());
    var request = HttpInboxRequest.matching(PUT, "/orders/{orderId}")
        .noContent()
        .deduplicateOn(pathMessageId("orderId"))
        .authorizer(HttpInbox.bearerToken(verifier, "orders", "orders:write"))
        .process(OrderCancelled, Orders, newEntity())
        .rollback(Rollback.matching(DELETE, "/orders/{orderId}")
            .noContent()
            .deduplicateOn(pathMessageId("orderId"))
            .authorizer(HttpInbox.bearerToken(verifier)))
        .build("PlaceOrder", UUID.randomUUID());

    var description = request.description().orElseThrow();
    assertThat(description.authorization()).isEqualTo(new Authorization.AccessToken(List.of("orders", "orders:write"), Set.of(PresentedToken.Scheme.Bearer)));
    assertThat(description.rollback().orElseThrow().authorization()).isEqualTo(new Authorization.AccessToken(List.of(), Set.of(PresentedToken.Scheme.Bearer)));
  }

  @Test
  public void describesTheSchemesTheAccessTokensMayBeSentWith() {
    var verifier = new AccessTokenVerifier(issuerKeys(), URI.create("https://idp.example.com"), null, Clock.systemUTC());
    var proofs = new DPoPProofs(URI.create("https://api.example.com"), Clock.systemUTC());
    var dpop = (Authorization.AccessToken) HttpInboxRequest.matching(PUT, "/orders/{orderId}")
        .noContent()
        .authorizer(HttpInbox.dpopToken(verifier, proofs, "orders"))
        .process(OrderCancelled, Orders, pathEntityId("orderId"))
        .build("CancelOrder", UUID.randomUUID())
        .description().orElseThrow().authorization();
    assertThat(dpop).isEqualTo(new Authorization.AccessToken(List.of("orders"), Set.of(PresentedToken.Scheme.DPoP)));
    assertThat(dpop.takesBearerToken()).isFalse();
    var either = HttpInboxRequest.matching(PUT, "/orders/{orderId}")
        .noContent()
        .authorizer(HttpInbox.accessToken(verifier, proofs))
        .process(OrderCancelled, Orders, pathEntityId("orderId"))
        .build("CancelOrder", UUID.randomUUID())
        .description().orElseThrow().authorization();
    assertThat(either).isEqualTo(new Authorization.AccessToken(List.of(), Set.of(PresentedToken.Scheme.Bearer, PresentedToken.Scheme.DPoP)));
  }

  @Test
  public void describesWhatFunctionsReadAsUndescribed() {
    var request = HttpInboxRequest.matching(POST, "/orders")
        .contentParser(m -> valid(new Change(new String(m.body()))))
        .deduplicateOn((_, change) -> valid(change.status()))
        .authorizer((_, _) -> Authorizations.authorized("someone"))
        .process(OrderCancelled, Orders, parseEntityId("POST /orders/(.*)", 1))
        .build("PlaceOrder", UUID.randomUUID());

    var description = request.description().orElseThrow();
    assertThat(description.content()).isEqualTo(new Content.Undescribed());
    assertThat(description.messageId()).contains(new Value.Undescribed());
    assertThat(description.authorization()).isEqualTo(new Authorization.Undescribed());
    assertThat(description.processes().getFirst().entity()).isEqualTo(new Entity.Undescribed());
    assertThat(description.rollback()).isEmpty();
  }

  @Test
  public void describesANewEntityAndRequestsWhichAreNotDeduplicated() {
    var request = HttpInboxRequest.matching(POST, "/orders")
        .contentParser(HttpInbox.jsonParser(Order.class))
        .process(OrderPlaced, Orders, r -> r.body(), newEntity())
        .build("PlaceOrder", UUID.randomUUID());

    var description = request.description().orElseThrow();
    assertThat(description.content()).isEqualTo(new Content.Json(Order.class, false));
    assertThat(description.messageId()).isEmpty();
    assertThat(description.processes().getFirst().entity()).isEqualTo(new Entity.New());
  }

  @Test
  public void hasNoDescriptionIfMatchedByAPredicate() {
    var request = HttpInboxRequest.matching(m -> m.method() == GET)
        .noContent()
        .process(OrderCancelled, Orders, newEntity())
        .build("Anything", UUID.randomUUID());
    assertThat(request.description()).isEmpty();
  }

  @Test
  public void hasNoDescriptionIfItsRollbackIsMatchedByAPredicate() {
    var request = HttpInboxRequest.matching(PUT, "/orders/{orderId}")
        .noContent()
        .deduplicateOn(pathMessageId("orderId"))
        .process(OrderCancelled, Orders, newEntity())
        .rollback(Rollback.matching(m -> m.method() == DELETE)
            .noContent()
            .deduplicateOn(HttpInboxRequest.parseMessageId("DELETE /orders/(.*)", 1)))
        .build("PlaceOrder", UUID.randomUUID());
    assertThat(request.description()).isEmpty();
  }

  @Test
  public void refusesAPathParameterTheTemplateDoesNotHave() {
    assertThatThrownBy(() -> HttpInboxRequest.matching(PUT, "/orders/{orderId}")
        .noContent()
        .process(OrderCancelled, Orders, pathEntityId("id"))
        .build("CancelOrder", UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The request CancelOrder takes its entity id from the path parameter id, which its path template /orders/{orderId} doesn't have");
    assertThatThrownBy(() -> HttpInboxRequest.matching(PUT, "/orders/{orderId}")
        .noContent()
        .deduplicateOn(pathMessageId("messageId"))
        .process(OrderCancelled, Orders, newEntity())
        .build("CancelOrder", UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The request CancelOrder takes its message id from the path parameter messageId, which its path template /orders/{orderId} doesn't have");
    assertThatThrownBy(() -> HttpInboxRequest.matching(PUT, "/orders/{orderId}")
        .noContent()
        .deduplicateOn(pathMessageId("orderId"))
        .process(OrderCancelled, Orders, newEntity())
        .rollback(Rollback.matching(DELETE, "/orders")
            .noContent()
            .deduplicateOn(pathMessageId("messageId"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The rollback takes its message id from the path parameter messageId, which its path template /orders doesn't have");
  }

  @Test
  public void refusesAPathParameterWithAPredicate() {
    assertThatThrownBy(() -> HttpInboxRequest.matching(m -> m.method() == PUT)
        .noContent()
        .process(OrderCancelled, Orders, pathEntityId("orderId"))
        .build("CancelOrder", UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The request CancelOrder takes its entity id from the path parameter orderId, which it can't, as it matches requests by a predicate rather than a path template");
  }

  @Test
  public void refusesAnInvalidTemplate() {
    assertThatThrownBy(() -> HttpInboxRequest.matching(PUT, "orders"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The path template orders doesn't start with /");
    assertThatThrownBy(() -> HttpInboxRequest.matching(PUT, "/orders/{orderId}/lines/{orderId}"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The path template /orders/{orderId}/lines/{orderId} has the parameter orderId twice");
    assertThatThrownBy(() -> HttpInboxRequest.matching(PUT, "/orders/order-{orderId}"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The path template /orders/order-{orderId} has a segment which is neither literal nor a parameter: order-{orderId}");
    assertThatThrownBy(() -> HttpInboxRequest.matching(PUT, "/orders?dryRun=true"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("The path template /orders?dryRun=true has a segment which is neither literal nor a parameter: orders?dryRun=true");
  }

}
