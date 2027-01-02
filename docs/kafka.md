# Kafka

Kafka is a transport of the [inbox](inbox.md) and the [outbox](outbox.md). Its inbox requests are records a consumer
polls from the topics of the inbox, and its outbox requests records an idempotent producer sends, whose replies are the
broker's acknowledgements. This page describes what is particular to Kafka; the inbox and outbox pages describe the rest.

The Kafka transport is in a repository of its own, [transport-kafka](https://github.com/the-backend-project/transport-kafka),
built on the released libraries, so the core and the applications that don't use Kafka don't depend on it. Its
[README](https://github.com/the-backend-project/transport-kafka#readme) says how an application adds it, with examples.

| Module       | What it has                                                                    |
|--------------|--------------------------------------------------------------------------------|
| kafka-common | `KafkaRecord`, `KafkaDataType`                                                 |
| kafka-inbox  | `KafkaInbox`, `KafkaInboxRequest`, `KafkaInboxConsumer`                        |
| kafka-outbox | `KafkaOutbox`, `KafkaAtLeastOnceBuilder`, `KafkaOutboxProducer`, `KafkaReply`, `KafkaEventTypes` |
| kafka-functions | `KafkaTriggerFilter`, which takes the records the Azure Functions host delivers, until [transport-kafka#30](https://github.com/the-backend-project/transport-kafka/issues/30) replaces it |

The modules use `kafka-clients`, Kafka's own client library, and work in a native image.

## Messages and replies

The messages of Kafka are `KafkaRecord<V>`s: a topic, a key, headers and a value of type `V`, and, for a record
received, its partition, offset and timestamp. The key, the values of the headers and the value may be any bytes, as
Kafka doesn't say what they are. A record is stored in the event log as text, which reads like the record: a line with
its topic, partition, offset and timestamp, a line with its key, a line per header, and the value, with the bytes of the
key and headers which aren't printable UTF-8 percent-encoded.

An inbox request replies with nothing the producer sees: its replies are the `Outcome`s of transport-inbox, accepted,
rejected or failed, with a reason (see [transports](inbox.md#transports)). An outbox request's reply is a `KafkaReply`:
the broker's `Acknowledged`, with the partition, offset and timestamp the record was stored with, or `Refused`, with an
error which sending the record again won't change, e.g. `RecordTooLargeException`, or a topic which doesn't exist or the
producer may not write to.

## Inboxes

`KafkaInboxRequest.topic(..)` builds an inbox request taking the records of a topic, which a `KafkaInbox` routes to it,
with `KafkaRequestRouting`, a routing of its own name and id, so it runs next to an HTTP inbox in one state machine. The
application completes a record by triggering `KafkaInbox.RequestCompleted`, `InvalidRequestCompleted` or
`FailedRequestCompleted` on `KafkaInbox.Request`, the group of the Kafka inbox requests, as it does on `HttpInbox.Request`
for HTTP. The builder is the inbox's, in Kafka's terms:

| Kafka builder              | Inbox definition                                                                  |
|----------------------------|-----------------------------------------------------------------------------------|
| `topic(..)`, `matching(..)` | The matcher: the records of the topic, and of those the ones the matcher matches |
| `contentParser(..)`, e.g. `KafkaInbox.jsonParser(..)` | The content parser of the value                        |
| `deduplicateOn(..)`        | `deduplicateOn`, by default the header `message-id`, or the topic, partition and offset |
| `normalizer(..)`           | The normalizer, by default leaving out the partition, offset and timestamp        |
| `process(..)`, `when(..)`  | The processes and their routes                                                    |

A record has no authorization, so a Kafka inbox request has no authorizer, nor a rollback, replies of its own or
masking. Every record is deduplicated: the topic, partition and offset are unique, so a record without a message id is
deduplicated by them, e.g. `orders-3@42`, which recognises a record delivered again but not one sent again.

### The consumer

A `KafkaInboxConsumer` consumes the records of the topics of the inbox, with a Kafka consumer of a consumer group,
which needs a `group.id`. It processes the records of a partition one at a time, in order, and the partitions of a
poll in parallel, each record in a transaction of the state machine.

The consumer commits the offset of a record once its transaction is committed, after each poll, so a record is
processed at least once, and once only as the inbox deduplicates it. It commits a record with any outcome, failed
included: the outcome is stored, and a record consumed again would only get it again. A record which can't be parsed,
has no message id or an entity id which isn't valid, or repeats a message id with other content, is stored as rejected,
with the reason, so it shows in the event log and the backoffice rather than blocking its partition. There is no
dead-letter topic. A record whose transaction fails, e.g. as the database is unavailable, has nothing stored: the consumer
seeks its partition back to it, and consumes it again after the retry backoff, so a record is never skipped. So does a
record without an outcome within the processing timeout, which gets the outcome stored if its transaction was committed
after all. A record of a topic which matches no inbox request of it is rejected as
unroutable and committed without being stored, as a request no HTTP inbox request matches is.

The events of a record get the correlation id of the header `correlation-id`, or a generated one prefixed with `SYS-` if
it has none, or one longer than the 36 characters the event log stores, which would fail its transaction every time.

### Records delivered by the Functions host

On [Azure Functions](deployment.md), an app scales to zero, and a consumer polling Kafka stops with it. There the
Functions host consumes the records, with the Kafka trigger of a function, and sends each invocation of the function to
the application, a custom handler, as a `POST` to the function's name. `KafkaTriggerFilter`, of `kafka-functions`, gives
the records to the Kafka inbox, with the same inbox requests as the consumer. It is a filter of the application's
`HttpServer`, which the HTTP server no longer has, as every request goes to the HTTP inbox (see
[The HTTP server](http.md#the-http-server)), so it works only with the releases before they were removed, until
[transport-kafka#30](https://github.com/the-backend-project/transport-kafka/issues/30) takes the invocations another
way.

A record delivered by the host is parsed, routed and deduplicated as a record polled is, since the host too delivers
at least once. An invocation is answered with `200 OK` once every record of it has an outcome, completed or
stored as rejected, and with `500 Internal Server Error` if a record's transaction fails or has no outcome within the
processing timeout, so that the host delivers it again. Its records that had outcomes are then repeats. A batch, with
`"cardinality": "MANY"`, is processed as a poll is: the records of a partition in order, until one fails, and the
partitions in parallel.

The trigger must have `"dataType": "string"`, which gives the whole record as JSON, with its position, key and headers.
By default the host commits the offsets of a failed invocation, and its records are lost, unless `host.json` and
`function.json` have it deliver them again until they are processed. [deploy-azure](deployment.md#kafka-on-event-hubs)
generates the functions of the triggers in its `kafkaTriggers` configuration with those settings, consuming from the
event hubs of an Event Hubs namespace (see
[Kafka on Event Hubs](https://github.com/the-backend-project/deploy-azure#kafka-on-event-hubs) in its README). For
other deployments, the
[README](https://github.com/the-backend-project/transport-kafka#records-delivered-by-the-azure-functions-host) of
transport-kafka shows the settings. The Event Hubs trigger, whose invocations have another format, isn't taken.

## Outboxes

`KafkaOutbox.atLeastOnce(valueType)` builds the [outbox](outbox.md) requests of Kafka, which send `KafkaRecord<V>`s with
a `KafkaOutboxProducer` and get `KafkaReply`s. The outbox marshals the value of a record with the value type into the
bytes sent. The builder is the outbox's, in Kafka's terms:

| Kafka builder             | Outbox builder                                                                      |
|---------------------------|-------------------------------------------------------------------------------------|
| `atLeastOnce(valueType)`  | The data type of the messages, and of the replies, which are `KafkaReply`s          |
| `producer(..)`            | The transport                                                                       |
| `onSuccess(..)`           | `onSuccess`, given the `Acknowledged`                                               |
| `isRefusalTransient(..)`  | `isFailureTransient` of a `Refused`, by default false. `isAccepted` is an `Acknowledged`, and `replyParser` takes every reply as valid, so `isRejectedByInvalidReply` and `isFailureByInvalidReplyTransient` never apply |

There is no `AtMostOnce` Kafka outbox, as no application has needed one: a consumer deduplicates a record it gets more
than once. What a request received is read with `KafkaOutbox.reply(request, log)`, the last `KafkaReply` stored.

A `KafkaOutboxProducer` is idempotent and waits for every in-sync replica, so a record the producer retries itself is
stored once. A record the outbox sends again, after a failure or a timeout, is a new record to the producer, which may
be stored twice: the consumer recognises it by its message id.

### Failures

Besides the failures of every outbox, the Kafka transport has its own, in `KafkaEventTypes`:

| Event type            | Sent | What happened                                                                         |
|-----------------------|------|---------------------------------------------------------------------------------------|
| `MetadataUnavailable` | No   | The producer had no metadata of the topic in time, e.g. as no broker could be reached |
| `ProducerBufferFull`  | No   | The producer's buffer had no room in time, as records are produced faster than the brokers take them |

The producer's own timeout, `delivery.timeout.ms`, is `TimeoutExpired`, and another error which sending again may change,
e.g. a broker which isn't available, is `SendFailed`: after both the record may have been stored. An error which sending
again won't change is a `Refused` reply rather than a failure.

### Headers and ordering

`KafkaOutbox.record(topic, context, value)` makes a record of the `DispatchContext` of the transition dispatching it:

| Part                     | What it is                                                                          |
|--------------------------|-------------------------------------------------------------------------------------|
| The key                  | The id of the entity dispatching the record, so the records of an entity go to the same partition |
| Header `message-id`      | A new id, which the record keeps when it is sent again, by which the Kafka inbox deduplicates it by default |
| Header `sequence-number` | The `eventNumber()` of the context, which grows with every transition of the entity |
| Header `correlation-id`  | The correlation id of the transition, which the Kafka inbox gives the events of the record |

A record without one header `message-id` fails the transition dispatching it. The outbox doesn't keep the order of the
records of an entity (see [ordering](outbox.md#ordering)): a record sent again may overtake one sent after it, although
they are in the same partition. A consumer which needs them in order puts them in order by `sequence-number`.
