# Transition models

## Input and output of an event type

An event type has two type parameters, `EventType<I, O>`, and so does the transition model of a transition on it,
`TransitionModel<I, O>`:

* **`I`, the input**, is the data an event of the type is triggered with: by `with(...)` of the transition triggering
  it, by the caller of `StateMachine.onEvent`, or by a delayed or conditional trigger, which stores it until the
  trigger fires. The transition calculates its event from it.
* **`O`, the output**, is the data of the event the transition stores in the entity's event log. `output(f)` calculates
  it from the data of the last step, and must not give null, which fails the transition. `output()` stores the event
  without data, which only an event type without data, of `DataType.none()`, may have: the state machine refuses a
  transition on an event type with data which ends in `output()`, when it is created. The output is also what a
  transition triggering the event gets back.

`EventType.of(name, id, dataType)` gives an event type whose input and output are the same, and
`EventType.of(name, id)` one with neither (`Void`). The [identity provider](identity-provider.md) has event types
of all kinds:

| Event type              | `I`                        | `O`            |
|-------------------------|----------------------------|----------------|
| `ClientRegistered`      | `Registration`             | `Registration` |
| `RegistrationRequested` | `Registration`             | `Void`         |
| `RegistrationAccepted`  | `(Registration, EntityId)` | `Registration` |
| `ClientIdClaimed`       | `String`                   | `String`       |

The factory methods of `EventType` also give the event types the state machine treats in a way of their own, each a
sub-type of `EventType`, which the state machine tells apart by their type:

| Factory method                     | Sub-type              | Its events                                                                     |
|------------------------------------|-----------------------|--------------------------------------------------------------------------------|
| `EventType.notStored(name, id, …)` | `EventType.NotStored` | Are not stored, see [Events and entities not stored](entities.md#events-and-entities-not-stored) |
| `EventType.request(name, id, …)`   | `EventType.Request`   | Are requests: a [rollback](#rolling-back-events) goes back over one of them at most |
| `EventType.rollback(name, id)`     | `EventType.Rollback`  | Roll the events of the entity back to an event number, see [Rolling back events](#rolling-back-events) |

## Steps

`TransitionModelBuilder` builds the transition model. It starts with `onEvent(type).to(state)`, every call after it,
such as `assemble`, `trigger` or `when`, adds a step, and `output()` ends it with the model. `severity(...)` right
after the state is not a step: it declares how much attention the event calls for when it is
[monitored](monitoring.md#severity).

When an event enters an entity, the model calculates the steps of the transition one by one, each from the one before
it. A step is a `TransitionStep<T>`, where `T` is its output: the data the next step is calculated from. The chain
starts with an `InputStep`, whose output is the input `I`, and ends with an `OutputStep`, whose output is the result of
the transition, a `ProcessResult<O>` with the new event if it is accepted. The steps in between turn one into the
other:

```mermaid
flowchart LR
    in(["Input I"]) --> input
    subgraph model ["TransitionModel#lt;I, O#gt;"]
        direction LR
        input["InputStep<br>I"] -- "assemble" --> assemble["AssembleStep<br>T"]
        assemble -- "trigger(...).on(...)" --> trigger["TriggerStep<br>(T, ProcessResult#lt;O1#gt;)"]
        trigger -- "output(f)" --> output["OutputStep<br>ProcessResult#lt;O#gt;"]
    end
    log[("Event log")] -.-> input
    output --> event(["Event with O"])
    event --> log
```

The input step also has what the other steps need besides the data: the entity's event log, its current state, the
timestamp, and the `Transaction` the step is part of. The output of each step is:

| Step                     | Added by                      | Output                                                                                        |
|--------------------------|-------------------------------|-----------------------------------------------------------------------------------------------|
| `InputStep`              | The event entering the entity | The input `I`                                                                                 |
| `AssembleStep`           | `assemble`, `map`             | What the assembler makes of the input and the event log, or the mapper of the data before it  |
| `TriggerStep`            | `trigger(...).on(...)`        | The output of the step before it, paired with the `ProcessResult<O1>` of the event triggered  |
| `DelayedTriggerStep`     | `trigger(...).after(...)`     | The output of the step before it. The step has the delayed event to store                     |
| `ConditionalTriggerStep` | `trigger(...).when(...)`      | The output of the step before it. The step has the conditional trigger to store               |
| `ActionStep`             | `trigger(action)`             | The output of the step before it. The step has the action to run after the changes are stored |
| `ChoiceStep`             | `when(...).then(...)`         | The output of the step before it, after the steps of the chosen transition                    |
| `OutputStep`             | `output`                      | The `ProcessResult<O>` of the transition                                                      |

## Triggering an event on another entity

An event triggered on another entity continues the chain into the transition of that entity. The data of the trigger,
`with(...)`, is the input `I1` of the triggered event type, and becomes the output of the `InputStep` of the triggered
transition. Its steps follow up to its `OutputStep`, whose `ProcessResult<O1>` the `TriggerStep` pairs with the data
it had before the trigger, and the chain goes on in the triggering transition.

An order reserving the items of an order line from their stock shows how the data goes from one entity to the
other. `OrderPlaced` takes the order line as input and stores it as output, and `StockReserved` takes the quantity to reserve as
input and stores the quantity left in stock as output:

```java
record OrderLine(UUID item, int quantity) {}
record Reservation(int quantity) {}
record Remaining(int quantity) {}

EventType<OrderLine, OrderLine> OrderPlaced = EventType.of("Order placed", placeId, DataType.json(OrderLine.class));
EventType<Reservation, Remaining> StockReserved = EventType.of(
    "Stock reserved",
    reserveId,
    DataType.json(Reservation.class),
    DataType.json(Remaining.class)
);
```

The transition of the order triggers `StockReserved` on the stock of the item, and the transition of the stock calculates
the quantity left from its event log:

```java
onEvent(OrderPlaced).to(OrderStates.Placed)
    .assembleInput()
    .trigger(StockReserved).with(line -> new Reservation(line.quantity())).on(Stock).identifiedBy(line -> entityId(line.item()))
    .output(d -> d.t1())

onEvent(StockReserved).toSelf()
    .assemble((reservation, log) -> new Remaining(remaining(log) - reservation.quantity()))
    .output(remaining -> remaining)
```

`identifiedBy` takes the entity selector of the entity the event is triggered on. An entity selected by an id event can
have a fallback, which selects it if no entity has the id, e.g. the last settlement of the merchant for a batch number
not claimed yet:

```java
.identifiedBy(d -> idEvent(BatchNumberClaimed, d.batchNumber(), lastIndexed(BatchIndexed, d.merchantId())))
```

```mermaid
flowchart TB
    subgraph order ["Order: OrderPlaced, EventType#lt;OrderLine, OrderLine#gt;"]
        direction LR
        o1["InputStep<br>OrderLine"] -- "assembleInput()" --> o2["AssembleStep<br>OrderLine"]
        o3["TriggerStep<br>(OrderLine, ProcessResult#lt;Remaining#gt;)"] -- "output(f)" --> o4["OutputStep<br>Accepted OrderPlaced, with OrderLine"]
    end
    subgraph stock ["Stock: StockReserved, EventType#lt;Reservation, Remaining#gt;"]
        direction LR
        s1["InputStep<br>Reservation"] -- "assemble" --> s2["AssembleStep<br>Remaining"]
        s2 -- "output(f)" --> s3["OutputStep<br>Accepted StockReserved, with Remaining"]
    end
    o2 -- "trigger(StockReserved)" --> s1
    s3 --> o3
```

Every step refers to the one before it, `previous`, so the steps of both transitions are stacked in one chain, with
the steps of the triggered transition nested between the step triggering it and the `TriggerStep`. Below, the first
step is on top, every step refers to the one above it, and the result of the transitions is the step at the bottom:

<div class="step-stack">
  <div class="step-stack-title">Order: OrderPlaced</div>
  <div class="step"><code>Input</code><span>OrderLine</span></div>
  <div class="step"><code>Assemble</code><span>OrderLine</span></div>
  <div class="step-stack">
    <div class="step-stack-title">Stock: StockReserved</div>
    <div class="step"><code>Input</code><span>Reservation</span></div>
    <div class="step"><code>Assemble</code><span>Remaining</span></div>
    <div class="step"><code>Output</code><span>ProcessResult&lt;Remaining&gt;</span></div>
  </div>
  <div class="step"><code>Trigger</code><span>(OrderLine, ProcessResult&lt;Remaining&gt;)</span></div>
  <div class="step"><code>Output</code><span>ProcessResult&lt;OrderLine&gt;</span></div>
</div>

The `TriggerStep` also refers to the step before the trigger, `outer`, here the `AssembleStep` of `OrderPlaced`, whose
output it pairs with the result of the triggered event. A step finds the `InputStep` of its own transition, with the
event log and the timestamp, by skipping over the nested transitions, from their `OutputStep` back to their
`InputStep`.

A triggered event isn't always accepted. Instead of an `OutputStep`, the triggered transition can then end with one
of these, whose `ProcessResult` the triggering transition can act on, e.g. with `when(...)`:

| Step            | When                                                                                |
|-----------------|-------------------------------------------------------------------------------------|
| `RejectedStep`  | The event is rejected, e.g. since the entity has no transition on it from its state |
| `UnknownIdStep` | The entity of the event is not found                                                |
| `PendingStep`   | The event is circular, i.e. on an entity already changed by the transaction         |
| `IdExistsStep`  | The id of an id event is held by another entity (see [existing ids](existing-ids.md)) |

## Mapping the data

`map(f)` turns the data of the step before it into new data for the steps after it, e.g. a value calculated from the
result of a trigger, which the choices after it read, instead of each calculating it again. The identity provider
verifies the client of a token request once, after looking the client up, and both the guard and the refusal read the
reason it failed:

```java
.trigger(Clients.ClientLookedUp).on(Client).identifiedBy(d -> idEvent(ClientIdClaimed, d.t1().clientId()))
.map(d -> tuple(d.t1(), d.t2(), authenticationFailure(d.t2(), d.t1().t1().secretHash(), d.t1().t1().assertion())))
.when(d -> d.t3() != null).then(refuse(), d -> invalidClient(d.t1().t1().clientId(), d.t1().t1().assertion(), d.t3()))
```

The mapper is given the data alone, not the event log, which `assemble` reads before the first step. It must be pure,
as the step may be calculated again when the changes are calculated again from a step before it (see
[Collecting the changes](#collecting-the-changes)). The one exception is `isRejected()` on the result of a trigger, as
`authenticationFailure` above calls, which marks the rejection as handled: done twice, it is the same as done once. It
adds nothing to the model, so [diagrams](diagrams.md) don't show it. A reverse model can't end in `map`, since nothing
would read the mapped data: `reversible(...)` refuses it with an `IllegalArgumentException` when the model is built.

## Choosing a transition

`when(predicate).then(model, f)` chooses another transition of the same entity, if the predicate holds for the
output of the step before it. `f` gives the input of the chosen transition's event type, and the steps of the chosen
transition follow, in the chain, up to its `OutputStep`. `otherwise(model, f)` ends the transition with the
transition chosen if no other one was. The event of the chosen transition is then the event stored; the output of the
transition itself is a `Completed` result referring to it.

A transition with choices always ends in `otherwise`, and the compiler sees to it: after `when(...).then(...)`, the
builder offers only another `when(...)`, `choice(...)` or `otherwise(...)`, not `output(...)`, `trigger(...)` or other
steps. The same goes for `when(...)` on the result of a trigger, and for `when(Map)` and `choice(List)`. So every
outcome of a choice is a transition the model names, and there is no last alternative left for the reader to infer,
as there would be if the transition fell through to its own output when none of its predicates holds. If nothing
should happen in that case, `otherwise` names it, usually with an event type of its own, e.g.
`.otherwise(onEvent(RequestIgnored).toSelf().output(), _ -> null)`.

The steps the transitions share go before the choice, and those of each outcome in the transition it chooses. A reverse
model can make a choice too, and is then given to `reversible(...)` ending in `otherwise`, e.g.
`reversible(assemble(...).when(p).then(m).otherwise(n))`.

The identity provider registers a client by `RegistrationRequested`, whose output is `Void`, and the event stored is
either `RegistrationRejected` or `RegistrationAccepted`, depending on whether the client id is taken:

```mermaid
flowchart LR
    in(["Registration"]) --> i1
    subgraph request ["RequestRegistration, EventType#lt;Registration, Void#gt;"]
        direction LR
        i1["InputStep<br>Registration"] -- "assemble" --> a1["AssembleStep<br>(Registration, EntityId)"]
        a1 -- "trigger(ClientIdClaimed)" --> t1["TriggerStep<br>((Registration, EntityId), ProcessResult#lt;String#gt;)"]
        o1["OutputStep<br>Completed"]
    end
    subgraph reject ["RejectRegistration, EventType#lt;Registration, Registration#gt;"]
        direction LR
        r1["InputStep<br>Registration"] --> r2["..."] --> r3["OutputStep<br>Accepted, with Registration"]
    end
    subgraph accept ["AcceptRegistration, EventType#lt;(Registration, EntityId), Registration#gt;"]
        direction LR
        c1["InputStep<br>(Registration, EntityId)"] --> c2["..."] --> c3["OutputStep<br>Accepted, with Registration"]
    end
    t1 -- "when(id exists)" --> r1
    t1 -- "otherwise" --> c1
    r3 -- "ChoiceStep" --> o1
    c3 -- "ChoiceStep" --> o1
```

### The events stored for a choice

Only the event of the chosen transition is stored in the entity's event log, never the one of the transition making
the choice, as a choice always ends in one of the transitions it names. The log of a client has `RegistrationAccepted` or `RegistrationRejected`, but never `RegistrationRequested`. A
chosen transition can make a choice too, and then the event stored is the one of the last transition chosen. The
changes of the steps before the choice are still stored, e.g. the `ClientIdClaimed` event triggered on another entity
above.

The current state of an entity is not stored either. It is found again from the log each time, by following the
transitions of the effective events, those not [rolled back](#rolling-back-events), from `Begin`. A stored event may be the result of a choice, so for each state, the
event types of the transitions from it are looked up with the choices expanded, i.e. as the event types of the
transitions they can choose. That has these consequences:

* **The state after a choice is the state of the chosen transition.** `RegistrationRequested` goes `to(States.Accepted)`,
  but that state is never used, since its event is never stored. A rejected registration ends in `States.Rejected`, the
  state of `RegistrationRejected`. A chosen transition with `toSelf()` stays in the state the choosing transition
  started from.
* **Rolling back uses the chosen transition.** The reverse model of a stored event is found in the same way, so it is
  the reverse model of the chosen transition that rolls the event back, not the one of the transition making the
  choice.
* **The path to a stored event must be unambiguous.** From any state, an event type can be on more than one
  transition, from that state or chosen, at any depth, by a transition from that state, and the first one found is
  used. That is only safe if the log doesn't need to tell them apart, i.e. if the paths to them have the same target
  state, the same reverse model, and the same delayed triggers and actions, which tell what the event did later, e.g.
  whether an action of it may still give an outcome. Otherwise, e.g. with two `RegistrationRejected` transitions going
  to different states, or of which only one runs an action, the state machine rejects the model when it is created,
  with an `IllegalArgumentException` naming the event type, the state, what differs and the two paths. Give the
  transitions their own event types, or share one `TransitionModel` between the choices. Reverse models are compared by
  identity, so transitions with one are only alike if they share it. Actions are compared with `equals`, which is
  identity too unless the action defines it, so share an action between the transitions, or give it an `equals` of
  its own, e.g. by making it a record. The
  immediate triggers of the paths may differ, as they are taken in the transaction of the event.
* **The severity is the one of the chosen transition.** The [severity](monitoring.md#severity) declared on the
  choosing transition has no effect, as its own event is never stored.
* **So is the mask.** An event is stored with the mask of the chosen transition, if it has one (see
  [masked events](entities.md#events-and-entities-not-stored)).
* **Data the choosing transition calculates is kept only through the chosen transition.** The choosing transition has
  no output, so anything it assembles, e.g. from another system, has to be passed on to the chosen transition, by
  `f`, and be in that transition's output to be read from the log later.
* **The result of the transition is that of the chosen one.** The choosing transition has no output of its own: it
  ends in a `Completed` result, which refers to the result of the chosen transition, and to the number of the event
  stored. A transition triggering the event can act on it with `isCompleted()`, and finds the stored event by
  `completed().entityId()` and `completed().eventNumber()`. The caller of `StateMachine.onEvent` gets the events
  stored, so the chosen one.

## Rolling back events

A rollback undoes the latest events of an entity. It is an event of a rollback type (`EventType.Rollback`) on the
entity, whose data is a `Rollback.Data` of the number of the event to roll back to and the reason, and it is triggered
like any other event, e.g. by the [HTTP inbox](inbox.md#rollback) when a request is rolled back:

```java
.trigger(EventsRolledBack).with(d -> new Rollback.Data(d.t3().eventNumber() - 1, "HTTP request"))
    .on(Order).identifiedBy(d -> entityId(d.t3().entityId()))
```

* **Which rollback types an entity accepts.** The built-in `BuiltinEventTypes.EventsRolledBack` is accepted in any
  state. A rollback type of the application's own, made by `EventType.rollback(name, id)`, is accepted in the states
  with a transition `rollbackOn(type)`, e.g. a payment is cancelled with `rollbackOn(PaymentCancelled)` from
  `Preauthorised` only. A reverse model is told the rollback type, so it can tell why its event is rolled back.
* **The event number.** It is the number of the last event kept. A negative number counts back from the rollback, so
  `-1` rolls back the last event. A rollback is rejected if there is nothing after the event, if the number is before
  the first event, or if more than one [request](#input-and-output-of-an-event-type) was logged after it, counting the
  events rolled back before as well.
* **What it does.** The effective events after the event rolled back to are rolled back, the latest first. Each event
  whose transition has a reverse model, given by `reversible(...)`, runs it in the transaction of the rollback, e.g. to
  send a reversal of a request the event sent. The reverse model reads the log as it was before the rollback, so it
  finds the data of the events it rolls back. The reverse model is the one of the transition that stored the event,
  also if a choice chose it (see [the events stored for a choice](#the-events-stored-for-a-choice)). The rollback is
  then stored, and the entity is in the state it was in after the last event kept.
* **The events rolled back stay in the log.** They are no longer effective: `EventLog.effectiveEvents()` leaves them
  out, and so do the methods of `EventLog` that read data from the log, such as `one`, `last` and `all`. The state of
  the entity is found from the effective events alone, so an event rolled back needs no transition any more, e.g. one
  of an earlier version of the application.
* **A rollback works on the effective events.** An event an earlier rollback rolled back stays rolled back, also if a
  later rollback is to an event after it. After events 1, 2 and 3, a rollback to 1 (event 4), event 5 and a rollback
  to 3 (event 6), only event 1 is effective: the second rollback rolls back event 5 alone, and doesn't bring back 2
  and 3.

A later transaction of a [session](sessions.md#what-a-later-transaction-sees) may find its entity rolled back by
another session. [Sequence diagrams](diagrams.md) draw the events rolled back struck through, and the triggers of the
reverse models after the rollback.

## Collecting the changes

When the transitions are calculated, the changes to store, i.e. the accepted events, the delayed events and the conditional
triggers, and the actions to run, are collected by following the chain back from its last step to its first. In the
order above, that gives the `OrderPlaced` and `StockReserved` events.

Every step is taken through the `Transaction` of the event, which records the result of the step. That makes it
possible to calculate the changes again from a step in the middle of the chain, without executing the steps before it
again, such as an assembler reading from another system.
