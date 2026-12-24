# Existing ids

An id event claims an id for an entity, and is unique among the events of its type (see the
[data model](data-model.md#idevent)). Whether the id is taken can't be known for certain until the changes
are stored, since another instance can claim it in the meantime. The state machine therefore calculates the changes as
if the id were free, and stores them. If an id is found to be taken, the database rejects the transaction on the
unique index, and the state machine

1. reads the event log of the entity holding the id,
2. tells the [`Transaction`](transition-models.md#collecting-the-changes) that the id exists, and
3. calculates the changes again, from the [step](transition-models.md#steps) triggering the id.

The steps before the trigger are not executed again, but get the results recorded for them, so the transaction doesn't
start over. When the id event is triggered again, its result is an `IdExistsStep`, with the entity
holding the id, instead of the event being accepted. The `ProcessResult` of the trigger is then `IdExists`, which the
transition can act on. The [card payment template](cardpayments.md) rejects a merchant whose id is taken this way:

```java
onEvent(MerchantCreated).to(Active)
    .assemble(c -> tuple(c.input(), c.entityId()))
    .trigger(MerchantIdClaimed).with(d -> d.t1().id()).on(Ids).identifiedBy(d -> entityId(d.t2(), CreateIfNotExists))
    .when(d -> d.t2().isIdExists()).then(rejectMerchant, d -> d.t1().t1().id())
    .otherwise(activateMerchant, d -> d.t1().t1())
```

If a step before the trigger was rejected, all the steps are executed again, since whether a rejection is handled is
decided by the steps after it.

All the steps are executed again too if another id is claimed before the trigger. Replaying that claim would store it
along with the steps that handle the taken id, although the transaction might not have claimed it had it known, and
the id would be claimed for good by a transaction that was refused. A transition that claims several ids can then read
whether the later ones are taken before it claims the first, and take a branch that claims nothing when one is: the
read is executed again, and finds the id the other transaction stored. Two registrations of a client with the same
resource and different client ids, for example, both claim their client ids and then the resource. The one that finds
the resource taken calculates its changes again from the start, reads the resource as taken, and claims no client id.

The changes are not calculated again if the id is not triggered by any step, or if it
is found to exist even after they were calculated with it existing; the event then fails.
