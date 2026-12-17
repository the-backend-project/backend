package com.github.thxmasj.backend.core;

import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.WithEvent.onEvent;
import static com.github.thxmasj.backend.core.TransitionModelBuilder.assemble;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

public class EntityTypeChecksTest {

  enum States implements State {Requested, Accepted, Rejected}

  static EventType<Void, Void>
      Requested = EventType.of("Requested", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a01")),
      Retried = EventType.of("Retried", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a02")),
      Accepted = EventType.of("Accepted", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a03")),
      Rejected = EventType.of("Rejected", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a04"));

  /// The entity type whose transitions are checked, for a trigger on it. The one checked is created by [#check(Map)]
  /// with its id.
  static final EntityType Self = EntityType.of("Self", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a00"), Map::of);

  /// Checks the transitions of a stored entity type with the id of [#Self]
  static void check(Map<State, List<TransitionModel<?, ?>>> transitions) {
    check(transitions, true);
  }

  /// Checks the transitions of an entity type with the id of [#Self], stored or not
  static void check(Map<State, List<TransitionModel<?, ?>>> transitions, boolean stored) {
    EntityTypeChecks.check(stored
        ? EntityType.of(Self.name(), Self.id(), () -> transitions)
        : EntityType.notStored(Self.name(), Self.id(), () -> transitions));
  }

  /// The timeout of an action is required, as a rejected event triggered on its entity is retried until it has passed
  /// since the action was triggered, so a transition triggering an action whose timeout is null can't be created
  @Test
  public void aTransitionTriggeringAnActionWithoutATimeoutCantBeCreated() {
    Action<Void> untimed = new Action<>() {
      @Override public String name() {return "Untimed";}
      @Override public List<EventType<?, ?>> outcomes() {return List.of(Retried);}
      @Override public reactor.core.publisher.Mono<InputEvent<?>> execute(Void data, Duration timeLeft) {
        return reactor.core.publisher.Mono.empty();
      }
      @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(Retried, null);}
      @Override public Duration timeout() {return null;}
    };
    var broken = EntityType.of("Untimed", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a30"), () -> Map.of(
        Begin, List.of(onEvent(Requested).to(States.Accepted).assembleInput().trigger(untimed).with(d -> d).output(d -> d))
    ));
    var e = assertThrows(IllegalArgumentException.class, () -> EntityTypeChecks.check(List.of(broken)));
    assertTrue(e.getMessage().contains("The timeout of the action Untimed is null"), e.getMessage());
  }

  /// Every action gives an outcome within its timeout, so a transition triggering an action whose timeout is zero, as
  /// it gives its outcome at once, can't be created
  @Test
  public void aTransitionTriggeringAnActionWithATimeoutOfZeroCantBeCreated() {
    Action<Void> instant = new Action<>() {
      @Override public String name() {return "Instant";}
      @Override public List<EventType<?, ?>> outcomes() {return List.of(Retried);}
      @Override public reactor.core.publisher.Mono<InputEvent<?>> execute(Void data, Duration timeLeft) {
        return reactor.core.publisher.Mono.empty();
      }
      @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(Retried, null);}
      @Override public Duration timeout() {return Duration.ZERO;}
    };
    var broken = EntityType.of("Instant", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a31"), () -> Map.of(
        Begin, List.of(onEvent(Requested).to(States.Accepted).assembleInput().trigger(instant).with(d -> d).output(d -> d))
    ));
    var e = assertThrows(IllegalArgumentException.class, () -> EntityTypeChecks.check(List.of(broken)));
    assertTrue(e.getMessage().contains("The timeout of the action Instant is PT0S, but must be positive"), e.getMessage());
  }

  /// A timeout too long for the timer of the action to count, e.g. one meant as never, is refused rather than fail
  /// when the action is triggered, with no outcome
  @Test
  public void aTransitionTriggeringAnActionWithATimeoutTooLongCantBeCreated() {
    Action<Void> forever = new Action<>() {
      @Override public String name() {return "Forever";}
      @Override public List<EventType<?, ?>> outcomes() {return List.of(Retried);}
      @Override public reactor.core.publisher.Mono<InputEvent<?>> execute(Void data, Duration timeLeft) {
        return reactor.core.publisher.Mono.empty();
      }
      @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(Retried, null);}
      @Override public Duration timeout() {return Duration.ofSeconds(Long.MAX_VALUE);}
    };
    var broken = EntityType.of("Forever", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a32"), () -> Map.of(
        Begin,
        List.of(onEvent(Requested).to(States.Accepted).assembleInput().trigger(forever).with(d -> d).output(d -> d))
    ));
    var e = assertThrows(IllegalArgumentException.class, () -> EntityTypeChecks.check(List.of(broken)));
    assertTrue(e.getMessage().contains("but must be positive and at most " + Action.MAX_TIMEOUT), e.getMessage());
  }

  /// Two event types of an entity type with the same id are refused, as its event log and its transitions tell its
  /// event types apart by their ids, while event types of different entity types may have the same id
  @Test
  public void eventTypesOfAnEntityTypeWithTheSameIdAreRefused() {
    var id = UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a10");
    var placed = EventType.of("Placed", id);
    var sent = EventType.of("Sent", id);
    var orders = EntityType.of("Orders", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a11"), () -> Map.of(
        Begin, List.of(onEvent(placed).to(States.Accepted).output()),
        States.Accepted, List.of(onEvent(sent).toSelf().output())
    ));
    var e = assertThrows(IllegalArgumentException.class, () -> EntityTypeChecks.check(List.of(orders)));
    assertTrue(e.getMessage().startsWith("The transitions of entity type Orders are refused: "), e.getMessage());
    assertTrue(e.getMessage().contains("Event types Placed and Sent have the same id " + id)
        || e.getMessage().contains("Event types Sent and Placed have the same id " + id), e.getMessage());
    var letters = EntityType.of("Letters", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a12"), () -> Map.of(
        Begin, List.of(onEvent(placed).to(States.Accepted).output())
    ));
    var parcels = EntityType.of("Parcels", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a13"), () -> Map.of(
        Begin, List.of(onEvent(sent).to(States.Accepted).output()),
        States.Accepted, List.of(onEvent(sent).toSelf().output())
    ));
    EntityTypeChecks.check(List.of(letters, parcels));
  }

  /// An event type is made once and shared by the transitions, so one made twice is refused, even if the two are equal,
  /// as they could differ, e.g. in their data types, once however many transitions use it. One made once is not.
  @Test
  public void anEventTypeMadeTwiceIsRefused() {
    var id = UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a18");
    var once = EventType.of("Sent", id);
    EntityTypeChecks.check(List.of(EntityType.of("Letters", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a19"), () -> Map.of(
        Begin, List.of(onEvent(once).to(States.Accepted).output()),
        States.Accepted, List.of(onEvent(once).toSelf().output())
    ))));
    // The second one is used twice, and refused once
    var again = EventType.of("Sent", id);
    var parcels = EntityType.of("Parcels", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a1a"), () -> Map.of(
        Begin, List.of(onEvent(EventType.of("Sent", id)).to(States.Accepted).output()),
        States.Accepted, List.of(onEvent(again).to(States.Rejected).output()),
        States.Rejected, List.of(onEvent(again).toSelf().output())
    ));
    var e = assertThrows(IllegalArgumentException.class, () -> EntityTypeChecks.check(List.of(parcels)));
    String refusal = "Event type Sent with id " + id + " is made twice";
    assertTrue(e.getMessage().contains(refusal), e.getMessage());
    assertEquals(e.getMessage().indexOf(refusal), e.getMessage().lastIndexOf(refusal), e.getMessage());
  }

  /// A transition on an event type which is null, e.g. a constant which isn't created yet, is refused with its entity
  /// type, and the other transitions are still checked, so their refusals are reported with it
  @Test
  public void aTransitionOnAnEventTypeWhichIsNullIsRefusedWithTheOtherRefusals() {
    var broken = EntityType.of("Broken", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a17"), () -> Map.of(
        Begin, List.of(
            onEvent((EventType<Void, Void>) null).to(States.Accepted).output(),
            onEvent(Requested).toSelf().output()
        )
    ));
    var e = assertThrows(IllegalArgumentException.class, () -> EntityTypeChecks.check(List.of(broken)));
    assertTrue(e.getMessage().startsWith("The transitions of entity type Broken are refused: "), e.getMessage());
    assertTrue(e.getMessage().contains("A transition from Begin is on an event type which is null"), e.getMessage());
    assertTrue(e.getMessage().contains("Requested"), e.getMessage());
  }

  /// An id or index entity type whose event types can't be found is reported under its own name, and doesn't hide the
  /// event types of the others with the same id
  @Test
  public void aBrokenIdEntityTypeDoesNotHideTheIdsOfTheOthers() {
    var id = UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a1b");
    var broken = IdEntityType.of("Broken", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a1c"), (EventType<?, ?>) null);
    var names = IdEntityType.of("Names", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a1d"), EventType.of("Name claimed", id, DataType.string()));
    var nicknames = IdEntityType.of("Nicknames", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a1e"), EventType.of("Name claimed", id, DataType.string()));
    var e = assertThrows(IllegalArgumentException.class, () -> EntityTypeChecks.check(List.of(broken, names, nicknames)));
    assertTrue(e.getMessage().contains("of an event type of Names, which the id and index events are told apart by"), e.getMessage());
    assertTrue(e.getMessage().contains("entity type Broken are refused: "), e.getMessage());
  }

  /// The events of the id and index entity types are found by their types alone, so two of them can't have event types
  /// with the same id
  @Test
  public void idAndIndexEventTypesWithTheSameIdAreRefused() {
    var id = UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a14");
    var names = IdEntityType.of("Names", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a15"), EventType.of("Name claimed", id, DataType.string()));
    var nicknames = IdEntityType.of("Nicknames", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a16"), EventType.of("Name claimed", id, DataType.string()));
    var e = assertThrows(IllegalArgumentException.class, () -> EntityTypeChecks.check(List.of(names, nicknames)));
    assertTrue(e.getMessage().contains("of an event type of Names, which the id and index events are told apart by"), e.getMessage());
  }

  /// Shared by the choices, as the same transition reached by more than one path
  private static final TransitionModel<Void, Void> acceptance = onEvent(Accepted).to(States.Accepted).assembleInput().output();

  private static TransitionModel<Void, Void> reject(State to) {
    return onEvent(Rejected).to(to).assembleInput().output();
  }

  private static TransitionModel<Void, Void> choosing(EventType<Void, Void> type, TransitionModel<Void, Void> rejection) {
    return onEvent(type).to(States.Requested)
        .assembleInput()
        .when(_ -> false).then(rejection)
        .otherwise(acceptance);
  }

  @Test
  public void uniquePathsAreAccepted() {
    assertDoesNotThrow(() -> check(Map.of(
        Begin, List.of(choosing(Requested, reject(States.Rejected))),
        States.Accepted, List.of(reject(States.Rejected))
    )));
  }

  @Test
  public void sameTransitionByTwoPathsIsAccepted() {
    var rejection = reject(States.Rejected);
    assertDoesNotThrow(() -> check(Map.of(
        Begin, List.of(choosing(Requested, rejection), choosing(Retried, rejection))
    )));
  }

  @Test
  public void alikeTransitionsBuiltSeparatelyAreAccepted() {
    assertDoesNotThrow(() -> check(Map.of(
        Begin, List.of(choosing(Requested, reject(States.Rejected)), choosing(Retried, reject(States.Rejected)))
    )));
  }

  @Test
  public void twoChoicesOfTheSameEventTypeAreRejected() {
    var e = assertThrows(IllegalArgumentException.class, () -> check(Map.of(
        Begin, List.of(choosing(Requested, reject(States.Rejected)), choosing(Retried, reject(States.Requested)))
    )));
    assertTrue(e.getMessage().startsWith("Event type Rejected has paths from Begin with different target states: "), e.getMessage());
  }

  @Test
  public void alikeTransitionsWithDifferentReverseModelsAreRejected() {
    var reversibleRejection = onEvent(Rejected).to(States.Rejected)
        .assembleInput()
        .reversible(assemble((_, _) -> null))
        .output();
    assertThrows(IllegalArgumentException.class, () -> check(Map.of(
        Begin, List.of(choosing(Requested, reject(States.Rejected)), choosing(Retried, reversibleRejection))
    )));
  }

  @Test
  public void choiceOfAnEventTypeTransitionedOnDirectlyIsRejected() {
    assertThrows(IllegalArgumentException.class, () -> check(Map.of(
        Begin, List.of(choosing(Requested, reject(States.Rejected)), reject(States.Requested))
    )));
  }

  /// Paths to the same event type may differ in their immediate triggers, which are taken in the transaction of the
  /// event, e.g. a rejection chosen after a transition which triggered an event and after one which didn't
  @Test
  public void pathsToTheSameEventTypeWithDifferentTriggersAreAccepted() {
    var triggering = onEvent(Rejected).to(States.Rejected).assembleInput().trigger(Retried).on(Self).identifiedBy(_ -> null).output();
    assertDoesNotThrow(() -> check(Map.of(
        Begin, List.of(choosing(Requested, reject(States.Rejected)), choosing(Retried, triggering))
    )));
  }

  @Test
  public void pathsToTheSameEventTypeWithDifferentDelayedTriggersAreRefused() {
    var delaying = onEvent(Rejected).to(States.Rejected).assembleInput().trigger(Retried).after(_ -> Duration.ofMinutes(1)).output();
    var e = assertThrows(IllegalArgumentException.class, () -> check(Map.of(
        Begin, List.of(choosing(Requested, reject(States.Rejected)), choosing(Retried, delaying))
    )));
    assertTrue(e.getMessage().startsWith("Event type Rejected has paths from Begin with different delayed triggers: "), e.getMessage());
  }

  @Test
  public void pathsToTheSameEventTypeWithDifferentActionsAreRefused() {
    Action<Void> notify = new Action<>() {
      @Override public String name() {return "Notify";}
      @Override public List<EventType<?, ?>> outcomes() {return List.of(Retried);}
      @Override public reactor.core.publisher.Mono<InputEvent<?>> execute(Void data, Duration timeLeft) {
        return reactor.core.publisher.Mono.just(new InputEvent<>(Retried, null));
      }
      @Override public InputEvent<?> failed(Throwable failure) {return new InputEvent<>(Retried, null);}
      @Override public Duration timeout() {return Duration.ofSeconds(1);}
    };
    var notifying = onEvent(Rejected).to(States.Rejected).assembleInput().trigger(notify).with(d -> d).output();
    var e = assertThrows(IllegalArgumentException.class, () -> check(Map.of(
        Begin, List.of(choosing(Requested, reject(States.Rejected)), choosing(Retried, notifying))
    )));
    assertTrue(e.getMessage().startsWith("Event type Rejected has paths from Begin with different actions: "), e.getMessage());
  }

  static EventType.NotStored<Void, Void> Viewed = EventType.notStored("Viewed", UUID.fromString("2c5f0a4e-8d1b-4f6a-9c3e-7b2d1e0f4a05"));

  @Test
  public void anEventNotStoredStayingInItsStateIsAccepted() {
    assertDoesNotThrow(() -> check(Map.of(
        Begin, List.of(acceptance),
        States.Accepted, List.of(onEvent(Viewed).toSelf().output())
    )));
    assertDoesNotThrow(() -> check(Map.of(
        Begin, List.of(acceptance),
        States.Accepted, List.of(onEvent(Viewed).to(States.Accepted).output())
    )));
  }

  @Test
  public void anEventNotStoredChangingTheStateOfAStoredEntityIsRejected() {
    var e = assertThrows(IllegalArgumentException.class, () -> check(Map.of(
        Begin, List.of(acceptance),
        States.Accepted, List.of(onEvent(Retried).toSelf().assembleInput().when(_ -> true).then(onEvent(Viewed).to(States.Rejected).output()).otherwise(reject(States.Rejected)))
    )));
    assertTrue(e.getMessage().startsWith("Event type Viewed is not stored, but its transition from Accepted goes to Rejected"), e.getMessage());
  }

  /// An entity has at most one pending delayed trigger, so a transition can't trigger two
  @Test
  public void aTransitionWithTwoDelayedTriggersIsRejected() {
    var twice = onEvent(Retried).toSelf().trigger(Accepted).after(_ -> Duration.ofMinutes(1)).trigger(Rejected).after(_ -> Duration.ofMinutes(2)).output();
    var e = assertThrows(IllegalArgumentException.class, () -> check(Map.of(Begin, List.of(acceptance), States.Accepted, List.of(twice))));
    assertTrue(e.getMessage().startsWith("The transition on Retried triggers 2 delayed events"), e.getMessage());
  }

  /// A choosing transition with two delayed triggers is refused once, by itself, and not again by each transition it
  /// may choose
  @Test
  public void twoDelayedTriggersOfAChoosingTransitionAreRefusedOnce() {
    var twiceChoosing = onEvent(Retried).toSelf()
        .trigger(Accepted).after(_ -> Duration.ofMinutes(1))
        .trigger(Rejected).after(_ -> Duration.ofMinutes(2))
        .when(_ -> false).then(acceptance, _ -> null)
        .when(_ -> false).then(reject(States.Rejected), _ -> null)
        .otherwise(onEvent(Requested).to(States.Requested).output(), _ -> null);
    var e = assertThrows(IllegalArgumentException.class, () -> check(Map.of(Begin, List.of(acceptance), States.Accepted, List.of(twiceChoosing))));
    assertEquals(
        "The transition on Retried triggers 2 delayed events, but an entity has at most one pending delayed trigger, so " +
            "the second would replace the first",
        e.getMessage()
    );
  }

  /// A delayed trigger of a transition chosen, after one of the transition choosing it, is refused by the transition
  /// chosen, which declares the second
  @Test
  public void aDelayedTriggerAfterOneOfTheChoosingTransitionIsRefusedByTheTransitionChosen() {
    var delayedChoosing = onEvent(Retried).toSelf()
        .trigger(Accepted).after(_ -> Duration.ofMinutes(1))
        .when(_ -> false).then(acceptance, _ -> null)
        .otherwise(onEvent(Rejected).to(States.Rejected).trigger(Requested).after(_ -> Duration.ofMinutes(2)).output(), _ -> null);
    var e = assertThrows(IllegalArgumentException.class, () -> check(Map.of(Begin, List.of(acceptance), States.Accepted, List.of(delayedChoosing))));
    assertTrue(e.getMessage().startsWith("The transition on Rejected triggers 2 delayed events, with the transitions choosing it, "), e.getMessage());
  }

  static EventType.NotStored<Void, Void> QuietlyRetried = EventType.notStored("Quietly retried", UUID.fromString("6f8a0c2e-4b1d-4e7a-b9cb-dfe1f3a5c7e9"));

  /// A transition with a delayed trigger which triggers an event not stored of the entity type with a delayed trigger
  /// too is refused, as on the same entity the two would have the same number
  @Test
  public void aDelayedTriggerWithAnotherOneNumberedAlikeIsRejected() {
    var delayedThenQuiet = onEvent(Retried).toSelf()
        .trigger(Accepted).after(_ -> Duration.ofMinutes(1))
        .trigger(QuietlyRetried).on(Self).identifiedBy(_ -> null)
        .output();
    var quiet = onEvent(QuietlyRetried).toSelf().trigger(Rejected).after(_ -> Duration.ofMinutes(2)).output();
    var e = assertThrows(IllegalArgumentException.class, () -> check(Map.of(Begin, List.of(acceptance), States.Accepted, List.of(delayedThenQuiet, quiet))));
    assertTrue(e.getMessage().startsWith("The transition on Retried triggers Quietly retried, which isn't stored and has a delayed trigger"), e.getMessage());
    var quietWithoutDelay = onEvent(QuietlyRetried).toSelf().output();
    assertDoesNotThrow(() -> check(Map.of(Begin, List.of(acceptance), States.Accepted, List.of(delayedThenQuiet, quietWithoutDelay))));
    // On another entity type, the two delayed triggers are on different entities
    Map<State, List<TransitionModel<?, ?>>> transitions = Map.of(Begin, List.of(acceptance), States.Accepted, List.of(delayedThenQuiet, quiet));
    assertDoesNotThrow(() -> EntityTypeChecks.check(EntityType.of("Another", UUID.randomUUID(), () -> transitions)));
    // On a group which includes the entity type, it may be the same entity
    var onGroup = onEvent(Retried).toSelf()
        .trigger(Accepted).after(_ -> Duration.ofMinutes(1))
        .trigger(QuietlyRetried).on(EntityTypeGroup.of("Group", UUID.randomUUID(), m -> m.id().equals(Self.id()))).identifiedBy(_ -> null)
        .output();
    assertThrows(IllegalArgumentException.class, () -> check(Map.of(Begin, List.of(acceptance), States.Accepted, List.of(onGroup, quiet))));
  }

  /// All the refusals of an entity type are reported together, so it is fixed in one go
  @Test
  public void allRefusalsAreReportedTogether() {
    var twice = onEvent(Retried).toSelf().trigger(Accepted).after(_ -> Duration.ofMinutes(1)).trigger(Rejected).after(_ -> Duration.ofMinutes(2)).output();
    var e = assertThrows(IllegalArgumentException.class, () -> check(Map.of(
        Begin, List.of(acceptance),
        States.Accepted, List.of(twice),
        States.Rejected, List.of(onEvent(Retried).to(States.Requested).output())
    )));
    assertTrue(e.getMessage().startsWith("2 refusals of the transitions:"), e.getMessage());
    assertTrue(e.getMessage().contains("- The transition on Retried triggers 2 delayed events"), e.getMessage());
    assertTrue(e.getMessage().contains("- State Rejected is not reached from Begin"), e.getMessage());
  }

  /// A trigger numbered alike is refused once, by the transition it is declared on, and not again by each transition
  /// it may choose
  @Test
  public void aDelayedTriggerNumberedAlikeOfAChoosingTransitionIsRefusedOnce() {
    var delayedThenQuietChoosing = onEvent(Retried).toSelf()
        .trigger(Accepted).after(_ -> Duration.ofMinutes(1))
        .trigger(QuietlyRetried).on(Self).identifiedBy(_ -> null)
        .when(_ -> false).then(acceptance, _ -> null)
        .when(_ -> false).then(reject(States.Rejected), _ -> null)
        .otherwise(onEvent(Requested).to(States.Requested).output(), _ -> null);
    var quiet = onEvent(QuietlyRetried).toSelf().trigger(Rejected).after(_ -> Duration.ofMinutes(2)).output();
    var e = assertThrows(IllegalArgumentException.class, () -> check(Map.of(
        Begin, List.of(acceptance),
        States.Accepted, List.of(delayedThenQuietChoosing, quiet),
        States.Rejected, List.of(quiet),
        States.Requested, List.of(quiet)
    )));
    assertTrue(e.getMessage().startsWith("The transition on Retried triggers Quietly retried, which isn't stored"), e.getMessage());
  }

  /// A transition is judged by the transition it chooses, whose event is stored, or not, and numbers its delayed
  /// trigger
  @Test
  public void aDelayedTriggerNumberedAlikeIsJudgedByTheTransitionChosen() {
    var delayedThenRetried = onEvent(Rejected).toSelf()
        .trigger(Accepted).after(_ -> Duration.ofMinutes(1))
        .trigger(Retried).on(Self).identifiedBy(_ -> null)
        .output();
    // A stored event which chooses one not stored, with a delayed trigger
    var retriedChoosingQuiet = onEvent(Retried).toSelf()
        .assembleInput()
        .otherwise(onEvent(QuietlyRetried).toSelf().trigger(Accepted).after(_ -> Duration.ofMinutes(2)).output(), d -> d);
    assertThrows(IllegalArgumentException.class, () -> check(Map.of(Begin, List.of(acceptance), States.Accepted, List.of(delayedThenRetried, retriedChoosingQuiet))));
    // An event not stored which chooses a stored one, with a delayed trigger, is numbered after it
    var quietChoosingStored = onEvent(QuietlyRetried).toSelf()
        .assembleInput()
        .otherwise(onEvent(Retried).toSelf().trigger(Accepted).after(_ -> Duration.ofMinutes(2)).output(), d -> d);
    var delayedThenQuiet = onEvent(Rejected).toSelf()
        .trigger(Accepted).after(_ -> Duration.ofMinutes(1))
        .trigger(QuietlyRetried).on(Self).identifiedBy(_ -> null)
        .output();
    assertDoesNotThrow(() -> check(Map.of(Begin, List.of(acceptance), States.Accepted, List.of(delayedThenQuiet, quietChoosingStored))));
  }

  /// A transition from `Begin` creates the entity, so it can't stay in `Begin`
  @Test
  public void aTransitionFromBeginStayingInBeginIsRejected() {
    var e = assertThrows(IllegalArgumentException.class, () -> check(Map.of(Begin, List.of(onEvent(Accepted).toSelf().output()))));
    assertTrue(e.getMessage().startsWith("The transition on Accepted from Begin stays in Begin"), e.getMessage());
  }

  /// Every entity is created from `Begin`, so an entity type without transitions from it, or with a state it doesn't
  /// lead to, is refused
  @Test
  public void aStateNotReachedFromBeginIsRejected() {
    var noBegin = assertThrows(IllegalArgumentException.class, () -> check(Map.of(
        States.Accepted, List.of(onEvent(Viewed).to(States.Rejected).output())
    )));
    assertTrue(noBegin.getMessage().startsWith("The entity type has transitions, but none from Begin"), noBegin.getMessage());
    var unreached = assertThrows(IllegalArgumentException.class, () -> check(Map.of(
        Begin, List.of(acceptance),
        States.Accepted, List.of(),
        States.Rejected, List.of(onEvent(Viewed).to(States.Requested).output())
    )));
    assertTrue(unreached.getMessage().startsWith("State Rejected is not reached from Begin"), unreached.getMessage());
  }

  @Test
  public void anEventNotStoredCreatingAnEntityOrOnAnEntityNotStoredMayChangeItsState() {
    assertDoesNotThrow(() -> check(Map.of(Begin, List.of(onEvent(Viewed).to(States.Accepted).output()))));
    // The entities of a stored entity type created by an event not stored are of the session only, so the states only they
    // reach may be left by events not stored
    assertDoesNotThrow(() -> check(Map.of(
        Begin, List.of(onEvent(Viewed).to(States.Requested).output()),
        States.Requested, List.of(onEvent(Viewed).to(States.Accepted).output())
    )));
    assertDoesNotThrow(() -> check(Map.of(
        Begin, List.of(acceptance),
        States.Accepted, List.of(onEvent(Viewed).to(States.Rejected).output())
    ), false));
  }

  /// An entity type whose transitions supplier fails doesn't hide the refusals of another entity type, so both are
  /// fixed in one go
  @Test
  public void aFailingSupplierAndARefusedEntityTypeAreBothReported() {
    var failure = new IllegalStateException("Not configured");
    var failing = EntityType.of("Failing", UUID.randomUUID(), () -> {throw failure;});
    var refused = EntityType.of("Refused", UUID.randomUUID(), () -> Map.of(
        Begin, List.of(onEvent(Requested).to(States.Requested)
            .trigger(Accepted).after(_ -> Duration.ofMinutes(1))
            .trigger(Rejected).after(_ -> Duration.ofMinutes(2))
            .output())
    ));
    var e = assertThrows(IllegalArgumentException.class, () -> EntityTypeChecks.check(List.of(failing, refused)));
    assertEquals(
        "The transitions of entity type Failing can't be created: java.lang.IllegalStateException: Not configured\n" +
            "The transitions of entity type Refused are refused: The transition on Requested triggers 2 delayed events, " +
            "but an entity has at most one pending delayed trigger, so the second would replace the first",
        e.getMessage()
    );
    assertSame(failure, e.getSuppressed()[0]);
  }

  /// Two instances of an entity type with the same id are refused, as they may differ
  @Test
  public void twoEntityTypesWithTheSameIdAreRefused() {
    var id = UUID.randomUUID();
    var e = assertThrows(IllegalArgumentException.class, () -> EntityTypeChecks.check(List.of(
        EntityType.of("First", id, Map::of),
        EntityType.of("Second", id, Map::of)
    )));
    assertTrue(e.getMessage().startsWith("Entity types First and Second have the same id"), e.getMessage());
  }
}
