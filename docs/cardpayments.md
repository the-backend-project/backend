<object data="../images/com.github.thxmasj.backend.templates.cardpayment.Payment.svg" type="image/svg+xml"></object>

[Open the diagram in full size](images/com.github.thxmasj.backend.templates.cardpayment.Payment.svg)

The state diagram of a settlement, which holds a merchant's credits and debits under a batch number:

<object data="../images/com.github.thxmasj.backend.templates.cardpayment.Settlement.svg" type="image/svg+xml"></object>

[Open the diagram in full size](images/com.github.thxmasj.backend.templates.cardpayment.Settlement.svg)

The entity types of card payments and how they relate through triggers:

<object data="../images/com.github.thxmasj.backend.templates.cardpayment.er.svg" type="image/svg+xml"></object>

[Open the diagram in full size](images/com.github.thxmasj.backend.templates.cardpayment.er.svg)

The template is created as a `CardPayments`, which creates the entity types of the merchants, the payments and the
settlements together, as they trigger events on each other. The outbox requests of a payment or a settlement send their
outcomes back to it, so each dispatcher is given as a factory of the entity type it is dispatched from, which the outbox
request is built with as its process entity type, e.g. `payment -> AtMostOnceDispatcher.of(authentication(payment),
...)`. The state machine runs its entity types when an [inbox](inbox.md) given to it triggers events on them, and
the outbox requests and ids they trigger events on.

The outbox requests of a payment follow the receivers and the delivery semantics, not the kinds of message. The
authentication and each operation on the acquirer, the authorisation, the preauthorisation, the capture and the refund,
have an outbox request of their own, as each calls its own outcomes back to the payment, and the authorisation, the
preauthorisation and the refund are rolled back by outbox requests of their own. The notifications call nothing back,
so they share one outbox request per receiver: `MerchantNotification` for the merchant, such as an approved
authorisation or a declined refund, and `AcquirerNotification` for the acquirer, of a failed authentication or a
capture requested too late. The kind of notification is the kind of the data given to its dispatcher, which creates the
message of each kind, e.g. with a `switch`:

```java
payment -> AtLeastOnceDispatcher.of(merchantNotifications(payment), notification -> switch (notification) {
  case MerchantNotification.ApprovedAuthorisation n -> approvedAuthorisation(n.authorisation(), n.acquirerResponse());
  case MerchantNotification.DeclinedRefund n -> declinedRefund(n.authorisation(), n.acquirerResponse());
  ...
})
```

As the notifications of a receiver are requests of one outbox request, their events are those of that outbox request,
whatever the kind of notification, and so are the dashboards and alerts built on them, e.g. for a merchant that doesn't
answer. A settlement has outbox requests of its own, the reconciliation with the acquirer and the approved cut-off to
the merchant, as an outbox request is built with the one entity type it is dispatched from.
