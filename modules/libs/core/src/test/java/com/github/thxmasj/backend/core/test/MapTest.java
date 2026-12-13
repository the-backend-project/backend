package com.github.thxmasj.backend.core.test;

import static com.github.thxmasj.backend.core.EntitySelector.entityId;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.EventTrigger.trigger;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Event;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.TransitionModel;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/// A transition maps its data after a trigger, once, for the choices after it to read
@Tag("database")
public class MapTest {

  enum States implements State {Open, Accepted, Refused}

  record Balance(int amount) {}
  record Purchase(UUID account, int amount) {}
  /// What is left on the account after the purchase, which the choice and the chosen transitions read
  record Left(int amount) {}

  static EventType<Balance, Balance> AccountOpened = EventType.of("Account opened", UUID.fromString("0b6f3d2a-7c41-4e8a-9f15-2a6d8c4e1b37"), DataType.json(Balance.class));
  static EventType<Void, Balance> BalanceLookedUp = EventType.of("Balance looked up", UUID.fromString("5d2a8e1f-3b67-4c90-8a24-e7f1c3b5d906"), DataType.none(), DataType.json(Balance.class));
  static EventType<Purchase, Void> PurchaseRequested = EventType.of("Purchase requested", UUID.fromString("9e4c1a7b-2f58-4d3e-b6a1-c8e2f4a6b015"), DataType.json(Purchase.class), DataType.none());
  static EventType<Left, Left> PurchaseAccepted = EventType.of("Purchase accepted", UUID.fromString("3a7e5c9d-1b24-4f6a-8c3e-d5f7b9a1c248"), DataType.json(Left.class));
  static EventType<Left, Left> PurchaseRefused = EventType.of("Purchase refused", UUID.fromString("7c1b9f3e-5d86-4a2b-9e47-f1a3c5e7d913"), DataType.json(Left.class));

  /// The times the mapper is applied
  static final AtomicInteger mapped = new AtomicInteger();

  static EntityType Account = EntityType.of("Account", UUID.fromString("2f8d4b6a-9e13-4c57-a1b9-3d5f7a9c1e64"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(onEvent(AccountOpened).to(States.Open).assembleInput().output(d -> d)),
      States.Open, List.of(
          onEvent(BalanceLookedUp).toSelf().assemble((_, log) -> log.one(AccountOpened)).output(d -> d)
      )
  ));

  static EntityType Purchases = EntityType.of("Purchase", UUID.fromString("6b3e9a1d-4c72-4f8e-b5d1-a7c9e3f5b182"), () -> Map.<State, List<TransitionModel<?, ?>>>of(
      Begin, List.of(
          onEvent(PurchaseRequested).to(States.Accepted)
              .assembleInput()
              .trigger(BalanceLookedUp).on(MapTest.Account).identifiedBy(d -> entityId(d.account()))
              .map(d -> {
                mapped.incrementAndGet();
                return new Left(d.t2().accepted().event().getUnmarshalledData().amount() - d.t1().amount());
              })
              .when(left -> left.amount() < 0).then(onEvent(PurchaseRefused).to(States.Refused).assembleInput().output(d -> d))
              .otherwise(onEvent(PurchaseAccepted).to(States.Accepted).assembleInput().output(d -> d))
      ),
      States.Accepted, List.of(),
      States.Refused, List.of()
  ));

  private static final StateMachine machine = Init.stateMachine(List.of(Account, Purchases));

  @Test
  public void theChoicesReadTheDataMappedOnce() {
    UUID account = machine.onEvent(trigger(AccountOpened, Account), new Balance(100)).blockFirst(Duration.ofSeconds(10)).entityId();

    mapped.set(0);
    assertEquals(new Left(30), purchase(account, 70).getUnmarshalledData());
    assertEquals(1, mapped.get());

    mapped.set(0);
    Event<?> refused = purchase(account, 130);
    assertEquals(PurchaseRefused, refused.type());
    assertEquals(new Left(-30), refused.getUnmarshalledData());
    assertEquals(1, mapped.get());
  }

  private static Event<?> purchase(UUID account, int amount) {
    return machine.onEvent(trigger(PurchaseRequested, Purchases), new Purchase(account, amount))
        .filter(e -> e.type().equals(PurchaseAccepted) || e.type().equals(PurchaseRefused))
        .blockFirst(Duration.ofSeconds(10));
  }

}
