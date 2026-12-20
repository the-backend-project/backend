package com.github.thxmasj.backend.core;

import com.github.thxmasj.backend.core.EventTrigger.ByConditional;
import com.github.thxmasj.backend.core.EventTrigger.ByDelayed;
import com.github.thxmasj.backend.core.EventTrigger.Conditional;
import com.github.thxmasj.backend.core.EventTrigger.Immediate;
import static com.github.thxmasj.backend.core.EntityType.Begin;
import static com.github.thxmasj.backend.core.Tuples.tuple;
import static java.time.Duration.ofHours;
import static java.time.Duration.ofMinutes;
import static java.time.Duration.ofSeconds;
import static java.util.Comparator.comparing;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toUnmodifiableSet;

import com.github.thxmasj.backend.core.EntitySelector.ById;
import com.github.thxmasj.backend.core.EntitySelector.ByIdEvent;
import com.github.thxmasj.backend.core.EntitySelector.ByIdFromSession;
import com.github.thxmasj.backend.core.EntitySelector.ByLastIndexed;
import com.github.thxmasj.backend.core.EntitySelector.ByLastReferencing;
import com.github.thxmasj.backend.core.StateMachine.ProcessResult.Accepted;
import com.github.thxmasj.backend.core.StateMachine.ProcessResult.Completed;
import com.github.thxmasj.backend.core.StateMachine.ProcessResult.IdExists;
import com.github.thxmasj.backend.core.StateMachine.ProcessResult.Pending;
import com.github.thxmasj.backend.core.StateMachine.ProcessResult.Rejected;
import com.github.thxmasj.backend.core.StateMachine.ProcessResult.UnknownId;
import com.github.thxmasj.backend.core.Tuples.Tuple3;
import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.core.database.EntityGroupNotInitialised;
import com.github.thxmasj.backend.core.database.UnknownEntity;
import com.github.thxmasj.backend.core.internal.ActionTrigger;
import com.github.thxmasj.backend.core.internal.EntityTypes;
import com.github.thxmasj.backend.core.internal.EventTypes;
import com.github.thxmasj.backend.core.internal.Transaction;
import com.github.thxmasj.backend.core.internal.Debug;
import com.github.thxmasj.backend.core.internal.DelayedEvent;
import com.github.thxmasj.backend.core.internal.TransitionStep;
import com.github.thxmasj.backend.core.internal.ResolvedEntityTypes;
import com.github.thxmasj.backend.core.internal.TransitionStep.ActionStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.AssembleStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.ChoiceStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.ConditionalTriggerStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.DelayedTriggerStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.IdExistsStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.InputStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.OutputStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.PendingStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.RejectedStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.TriggerStep;
import com.github.thxmasj.backend.core.internal.TransitionStep.UnknownIdStep;
import com.github.thxmasj.backend.core.internal.database.ChangeState;
import com.github.thxmasj.backend.core.internal.database.ChangeState.Change;
import com.github.thxmasj.backend.core.internal.database.ConditionalTrigger;
import com.github.thxmasj.backend.core.internal.database.DelayedTrigger;
import com.github.thxmasj.backend.core.internal.database.EventAlreadyExists;
import com.github.thxmasj.backend.core.internal.database.IdEventAlreadyExists;
import com.github.thxmasj.backend.core.internal.database.TriggerFiredElsewhere;
import com.github.thxmasj.backend.core.internal.database.Storage;
import com.github.thxmasj.backend.core.internal.database.StorageProvider;
import jakarta.annotation.Nullable;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.sql.DataSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.publisher.Sinks.EmitResult;
import reactor.core.publisher.Sinks.Many;
import reactor.util.context.Context;
import reactor.util.context.ContextView;
import reactor.util.retry.Retry;

public class StateMachine implements AutoCloseable {

  private static final int MAX_CONDITIONAL_TRIGGERS_PER_POLL = 10;
  /// The longest time the processing of an event given to [#onEvent(Immediate, Object)], or of the outcome of an
  /// action, is retried as it triggered an event which the state of its entity rejects, but may accept shortly (see
  /// [RejectedEvent#canRetry()]), whatever the timeouts of the actions which may change the states
  private static final Duration MAX_RETRY_DURATION = Duration.ofSeconds(10);
  /// The time before the end of the timeout given to [#onEvent(Immediate, Object, Duration)] at which the processing
  /// of the event stops being retried for a rejection which may be accepted shortly, so that the last attempt, which
  /// handles the rejection, comes before the caller gives up
  private static final Duration RETRY_MARGIN = Duration.ofSeconds(1);
  /// The time after the timeout of an action that it still counts as pending for an event rejected by an entity
  /// waiting for its outcome (see [#actionPending]), so that the event is tried again until a delayed trigger at the
  /// same timeout, e.g. `TimeoutExpired` of an outbox request, has been fired and moved the entity on. The worker
  /// firing delayed triggers polls every second when it finds none, and the processing and the clocks of the instances
  /// take a little more.
  private static final Duration ACTION_TIMEOUT_MARGIN = Duration.ofSeconds(2);
  /// The longest timeout of a caller taken into account, as one this long doesn't shorten the retries
  private static final Duration MAX_CALLER_TIMEOUT = Duration.ofDays(1);
  /// The key in the Reactor context of the [System#nanoTime()] until which the processing of an event is retried as it
  /// triggered an event which may be accepted shortly. The whole event is processed again, from a new timestamp and
  /// the event logs as they are then, so that a transaction isn't stored with the timestamp of its first attempt. The
  /// outcome of an action, which is processed apart, has a deadline of its own.
  static final String RETRY_DEADLINE = "RetryDeadline";
  /// The key in the Reactor context of the [CallerDeadline] of the caller of [#onEvent(Immediate, Object, Duration)],
  /// which bounds the retries of the processing of its event, and of the outcomes of the actions it triggers, whose
  /// events reach the caller too, while the caller waits
  static final String CALLER_DEADLINE = "CallerDeadline";

  /// When the caller of [#onEvent(Immediate, Object, Duration)] gives up, by [System#nanoTime()], and whether it still
  /// waits for the events, which it stops doing once its flux ends, e.g. as it cancelled it after the event it waited
  /// for, as the HTTP server of an inbox does
  record CallerDeadline(long deadline, AtomicBoolean subscribed) {

    CallerDeadline(long deadline) {
      this(deadline, new AtomicBoolean(true));
    }

    /// Whether the caller still waits: its flux hasn't ended, and its timeout hasn't passed
    boolean isWaiting(long now) {
      return subscribed.get() && deadline - now > 0;
    }

  }
  /// The key in the Reactor context of the response sinks of the calls of [#onEvent(Immediate, Object)] the processing
  /// is part of, by the id of the entity whose stored events are emitted to each, also those stored with the outcomes
  /// of actions, whose processing gets a context with the sinks only.
  private static final String RESPONSE_SINKS = "ResponseSinks";
  /// The action run, and whose outcome is processed, in the context, see [OutcomeOf]
  private static final String OUTCOME_OF = "OutcomeOf";

  /// An action, which is run or whose outcome is processed, and the events stored by the transaction which triggered
  /// it, by entity id and event number. An event of the transaction may be the last event of an entity which rejects an
  /// event triggered in the processing, but this action's outcome doesn't count as pending for it, as it is the outcome
  /// processed.
  private record OutcomeOf(Action<?> action, Set<StoredEvent> events) {

    boolean isOf(Action<?> action, EventLog log) {
      return this.action == action && events.contains(new StoredEvent(log.entityId(), log.lastEventNumber()));
    }
  }

  private record StoredEvent(UUID entityId, int eventNumber) {}

  private final Function<List<String>, Mono<Void>> delayer;
  private final Clock clock;
  private final Listener listener;
  private final List<Looper<?>> workers = new ArrayList<>();
  /// The client of the database, or null for a state machine without one (see [#builder(List)])
  private final DatabaseClient client;
  /// The storage of the database, or null for a state machine without one, which stores nothing and finds no entity
  /// outside the session
  private final Storage storage;
  private final ResolvedEntityTypes resolved;
  private final Map<EntityType, Traverser> traversers;
  /// The entity types all of whose entities are stored, which the later transactions of a session read from the
  /// database rather than find among the events of the earlier ones
  private final Set<EntityType> storedOnly;
  private final Map<EntityType, List<EventType<?, ?>>> eventTypesByEntityType;
  /// The types of the events the transitions of the entity types trigger, at once, conditionally, delayed or when
  /// reversed. An event of another type can only be the outcome of an action, or be given from outside.
  private final Set<EventType<?, ?>> triggeredTypes;

  /// A state machine on the database behind the data source (see [Database#of(DataSource)]), which runs both workers,
  /// with no delayer or listener, and doesn't create the schema. See [Builder] for the rest.
  public StateMachine(
      List<? extends EntityType> entityTypes,
      DataSource dataSource,
      String schemaName
  ) {
    this(builder(entityTypes, dataSource, schemaName));
  }

  /// A state machine on the database behind the data source (see [Database#of(DataSource)]), which runs both workers.
  /// The parameters are those of [#StateMachine(Function, List, Database, DatabaseClient, DataSource, String, String, Clock, Listener)].
  public StateMachine(
      Function<List<String>, Mono<Void>> delayer,
      List<? extends EntityType> entityTypes,
      DataSource dataSource,
      DataSource schemaDataSource,
      String schemaName,
      String role,
      Clock clock,
      Listener listener
  ) {
    this(builder(entityTypes, dataSource, schemaName).delayer(delayer).createSchema(schemaDataSource, role).clock(clock)
        .listener(listener));
  }

  /// A state machine which runs both workers. See [Builder] to choose which of them to run.
  ///
  /// @param delayer delays the storing of new events until the returned [Mono] completes, e.g. for tests to hold a
  ///                request at an event. It is given a key `<correlation id>-<event type id>` of each new event, so an
  ///                event is identified by its [EventType#id()], which stays the same when the event type is renamed.
  ///                Null for no delay.
  /// @param entityTypes the entity types to run, each with its transitions, of which the state machine also runs the
  ///                     entity types the transitions trigger events on, and so on. It is enough to give the entity
  ///                     types which nothing triggers events on, e.g. the entity types of an inbox (see
  ///                     `HttpInbox#entityTypes()`). An [EntityTypeGroup] is not one of them, since it has no entities
  ///                     of its own.
  /// @throws IllegalArgumentException if one of the entity types given is an [EntityTypeGroup], if two of the entity
  ///                                  types run have the same id, or if the transitions of entity types are refused or
  ///                                  can't be created, e.g. as their supplier fails, with the refusals and failures of
  ///                                  every entity type, each named
  /// @throws NullPointerException if one of the entity types given is null, e.g. a constant not created yet
  /// @param client a client of the database, which is closed with the state machine
  /// @param schemaDataSource a data source of the database to create the schema with, or null if it is created
  ///                         elsewhere
  public StateMachine(
      Function<List<String>, Mono<Void>> delayer,
      List<? extends EntityType> entityTypes,
      Database database,
      DatabaseClient client,
      DataSource schemaDataSource,
      String schemaName,
      String role,
      Clock clock,
      Listener listener
  ) {
    this(builder(entityTypes, database, client, schemaName).delayer(delayer).createSchema(schemaDataSource, role)
        .clock(clock).listener(listener));
  }

  /// If the state machine can't be built, the client or data source it was given is closed, as it would have been with
  /// the state machine
  private StateMachine(Builder builder) {
    DatabaseClient client = null;
    try {
      List<EntityType> checked = EntityTypeChecks.check(builder.entityTypes);
      if (builder.withoutDatabase())
        EntityTypeChecks.requireStoringNothing(checked);
      this.traversers = traversers(checked);
      this.storedOnly = storedOnly(checked);
      this.resolved = ResolvedEntityTypes.ofResolved(checked);
      Debug.log("Supported entity types:\n" + checked.stream().map(EntityType::name).collect(joining("\n")));
      this.eventTypesByEntityType = resolved.eventTypesByEntityType();
      this.triggeredTypes = Replay.triggeredTypes(resolved.entityTypes());
      this.delayer = builder.delayer != null ? builder.delayer : _ -> Mono.empty();
      this.clock = builder.clock;
      this.listener = builder.listener;
      if (builder.withoutDatabase()) {
        // Nothing is stored, so there is no storage, and no delayed or conditional triggers for workers to fire
        this.client = null;
        this.storage = null;
        Debug.log("Initialized " + getClass().getName() + " without a database");
        return;
      }
      Database database = builder.database != null ? builder.database : Database.of(builder.dataSource);
      if (builder.schemaDataSource != null) {
        database.createSchema(builder.schemaDataSource, builder.schemaName, builder.role)
            .timeout(Duration.ofSeconds(20), Mono.error(new RuntimeException("Schema creation timed out. Is the database running?")))
            .block();
      }
      client = builder.dataSource != null ? database.client(builder.dataSource) : builder.client;
      this.client = client;
      this.storage = StorageProvider.storage(database, client, resolved, builder.schemaName, clock);
      if (builder.delayedTriggerWorker) {
        Looper<WorkerStatus> delayedTriggerLooper = new Looper<>(
            "DelayedTriggerWorker",
            false,
            () -> fireDelayedTriggers().flux().switchIfEmpty(Flux.just(WorkerStatus.Empty)),
            status -> switch (status) {
              case Ok -> Duration.ZERO;
              case Empty -> ofSeconds(1);
              case Error -> ofSeconds(10);
            }
        );
        delayedTriggerLooper.loop();
        workers.add(delayedTriggerLooper);
      }
      if (builder.conditionalTriggerWorker) {
        Looper<WorkerStatus> conditionalTriggerLooper = new Looper<>(
            "ConditionalTriggerWorker",
            false,
            () -> fireConditionalTriggers().flux(),
            _ -> ofSeconds(1)
        );
        conditionalTriggerLooper.loop();
        workers.add(conditionalTriggerLooper);
      }
      Debug.log("Initialized " + getClass().getName() + " on database schema " + builder.schemaName);
    } catch (RuntimeException | Error e) {
      stopWorkers();
      try {
        if (client != null)
          client.close();
        else if (builder.client != null)
          builder.client.close();
        else if (builder.dataSource instanceof AutoCloseable closeable)
          closeable.close();
      } catch (Exception closeFailure) {
        e.addSuppressed(closeFailure);
      }
      throw e;
    }
  }

  /// A builder of a state machine without a database, for an application which stores nothing: all its entities are of
  /// the session only, e.g. those of inbox requests which are not stored, and nothing is found after the session. It
  /// needs no database module, and runs no workers, as there are no delayed or conditional triggers to fire.
  ///
  /// Building it refuses the entity types run which could store anything, each named: a transition which may store an
  /// event, i.e. of an event type which is stored on an entity type which is stored, a delayed or a conditional
  /// trigger, and a trigger on an id or index entity type. An entity which isn't in the session, e.g. one selected by
  /// [EntitySelector#entityId(UUID)], is not found, and fails as a read of an unknown entity does.
  ///
  /// @param entityTypes the entity types to run, see
  ///                    [#StateMachine(Function, List, Database, DatabaseClient, DataSource, String, String, Clock, Listener)]
  public static Builder builder(List<? extends EntityType> entityTypes) {
    return new Builder(entityTypes, null, null, null, null);
  }

  /// A builder of a state machine on the database behind the data source (see [Database#of(DataSource)]), which is
  /// closed with the state machine, or if it can't be built
  ///
  /// @param entityTypes the entity types to run, see
  ///                    [#StateMachine(Function, List, Database, DatabaseClient, DataSource, String, String, Clock, Listener)]
  public static Builder builder(List<? extends EntityType> entityTypes, DataSource dataSource, String schemaName) {
    return new Builder(entityTypes, null, null, requireNonNull(dataSource, "dataSource"), schemaName);
  }

  /// A builder of a state machine on the database with the client, e.g. that of a reactive database module (see
  /// [Database#client(DatabaseClient.Config)]). The client is closed with the state machine, or if it can't be built,
  /// also if the database is null.
  ///
  /// @param entityTypes the entity types to run, see
  ///                    [#StateMachine(Function, List, Database, DatabaseClient, DataSource, String, String, Clock, Listener)]
  public static Builder builder(
      List<? extends EntityType> entityTypes,
      Database database,
      DatabaseClient client,
      String schemaName
  ) {
    requireNonNull(client, "client");
    if (database == null) {
      var e = new NullPointerException("database");
      try {
        client.close();
      } catch (Exception closeFailure) {
        e.addSuppressed(closeFailure);
      }
      throw e;
    }
    return new Builder(entityTypes, database, client, null, schemaName);
  }

  /// Builds a [StateMachine]. By default it runs both of its workers in the background: one fires the delayed triggers
  /// that are due, and one fires the conditional triggers whose conditions are met. Each worker can be disabled, e.g. so
  /// that an instance serves requests only, or so that each worker runs in a process of its own, as long as at least
  /// one instance runs each of them. The actions of a transaction are run by the instance which committed it, whatever
  /// workers it runs.
  public static class Builder {

    private final List<? extends EntityType> entityTypes;
    private final Database database;
    private final DatabaseClient client;
    private final DataSource dataSource;
    private final String schemaName;
    private Function<List<String>, Mono<Void>> delayer;
    private DataSource schemaDataSource;
    private String role;
    private Clock clock = Clock.systemUTC();
    private Listener listener;
    private boolean delayedTriggerWorker = true;
    private boolean conditionalTriggerWorker = true;
    private boolean built;

    private Builder(
        List<? extends EntityType> entityTypes,
        Database database,
        DatabaseClient client,
        DataSource dataSource,
        String schemaName
    ) {
      this.entityTypes = entityTypes;
      this.database = database;
      this.client = client;
      this.dataSource = dataSource;
      this.schemaName = schemaName;
    }

    /// Whether the state machine has no database, see [StateMachine#builder(List)]
    private boolean withoutDatabase() {
      return database == null && client == null && dataSource == null;
    }

    /// Delays the storing of new events, see
    /// [#StateMachine(Function, List, Database, DatabaseClient, DataSource, String, String, Clock, Listener)]
    public Builder delayer(Function<List<String>, Mono<Void>> delayer) {
      this.delayer = delayer;
      return this;
    }

    /// Creates the schema with the data source, as the role (see [Database#createSchema(DataSource, String, String)]),
    /// when the state machine is built. Without it, the schema is created elsewhere.
    ///
    /// @throws IllegalStateException if the state machine has no database (see [StateMachine#builder(List)]), so no
    ///                               schema
    public Builder createSchema(DataSource schemaDataSource, String role) {
      if (withoutDatabase())
        throw new IllegalStateException("A state machine without a database has no schema to create");
      this.schemaDataSource = schemaDataSource;
      this.role = role;
      return this;
    }

    /// The clock of the timestamps of the events and of the deadlines of the delayed triggers, by default, or if null,
    /// [Clock#systemUTC()]
    public Builder clock(Clock clock) {
      this.clock = clock != null ? clock : Clock.systemUTC();
      return this;
    }

    /// Is told about the events stored, see [Listener]
    public Builder listener(Listener listener) {
      this.listener = listener;
      return this;
    }

    /// Doesn't run the worker which fires the delayed triggers that are due, which another instance must then run. A
    /// state machine without a database runs no workers anyway.
    public Builder disableDelayedWorker() {
      this.delayedTriggerWorker = false;
      return this;
    }

    /// Doesn't run the worker which fires the conditional triggers whose conditions are met, which another instance
    /// must then run. A state machine without a database runs no workers anyway.
    public Builder disableConditionalWorker() {
      this.conditionalTriggerWorker = false;
      return this;
    }

    /// Builds the state machine, which may be done once only. If it fails, the client or data source given to the builder
    /// is closed.
    ///
    /// @throws IllegalArgumentException if the entity types are refused, see
    ///                                  [#StateMachine(Function, List, Database, DatabaseClient, DataSource, String, String, Clock, Listener)],
    ///                                  and for a state machine without a database those which could store anything
    ///                                  (see [StateMachine#builder(List)])
    /// @throws IllegalStateException if the builder has built a state machine already, as the two would share the
    ///                               client, or the data source, which closing one of them closes
    public StateMachine build() {
      if (built)
        throw new IllegalStateException("The builder has built a state machine already, which would share its client");
      built = true;
      return new StateMachine(this);
    }

  }


  /// Stops the workers firing delayed triggers and conditional triggers, waits for their ongoing work to complete,
  /// and closes the client, and with it any connection pool, if the state machine has a database. Requests should be
  /// stopped before this is called.
  @Override
  public void close() throws Exception {
    stopWorkers();
    if (client != null)
      client.close();
  }

  /// Stops the workers and waits for their ongoing work to complete
  private void stopWorkers() {
    workers.forEach(Looper::stop);
    try {
      for (var worker : workers)
        if (!worker.awaitStopped(ofSeconds(30)))
          Debug.log("Gave up waiting for a worker to stop");
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  /// The traversers of the transitions of the entity types, which are checked
  private static Map<EntityType, Traverser> traversers(List<EntityType> entityTypes) {
    var traversers = new HashMap<EntityType, Traverser>();
    for (var entityType : entityTypes)
      traversers.put(entityType, new Traverser(entityType));
    return traversers;
  }

  /// The entity types all of whose entities are stored: those which are stored, and whose events from `Begin` are all
  /// stored, as an event not stored there creates an entity of the session only
  private static Set<EntityType> storedOnly(List<EntityType> entityTypes) {
    return entityTypes.stream()
        .filter(EntityTypes::stored)
        .filter(entityType -> entityType.transitions().getOrDefault(Begin, List.of()).stream()
            .flatMap(transition -> transition.leaves().stream())
            .allMatch(leaf -> EventTypes.stored(leaf.eventType())))
        .collect(toUnmodifiableSet());
  }

  private EventLog emptyEventLog(EntityType entityType) {
    return new EventLog(entityType, Identifiers.newId(), List.of());
  }

  private EventLog emptyEventLog(EntityType entityType, UUID entityId) {
    return new EventLog(entityType, entityId, List.of());
  }

  enum WorkerStatus {Ok, Empty, Error}

  /// Fires the delayed trigger on the entity of the event log. The trigger is deleted with the change of its event.
  private <T> Mono<ProcessResult<?>> fire(DelayedTrigger<T> delayedTrigger, EventLog eventLog) {
    var trigger = new ByDelayed<>(
        delayedTrigger.eventType(),
        delayedTrigger.data(),
        delayedTrigger.entityId(),
        delayedTrigger.entityType(),
        delayedTrigger.correlationId()
    );
    Debug.log("fireDelayedTriggers with: " + trigger.eventType().name());
    return onEvent(trigger.correlationId(null), trigger.eventType(), trigger.data().apply(null), eventLog, null, TriggerType.DELAYED, null, null);
  }

  /**
   * Process the next delayed event that has reached its delayedTrigger.
   */
  Mono<WorkerStatus> fireDelayedTriggers() {
    var backoff = new DelaySpecification(ofSeconds(10), ofMinutes(10), ofHours(5), 1.5);
    return storage.nextDelayedTrigger().execute(backoff)
        .doOnNext(d -> Debug.log(ZonedDateTime.now() + ": Next delayed trigger: " + d))
        .zipWhen(delayedTrigger -> storage.eventsByEntityId().execute(delayedTrigger.entityType(), eventTypesByEntityType.get(delayedTrigger.entityType()), delayedTrigger.entityId())
            .switchIfEmpty(Mono.error(new RuntimeException("Unknown entity " + delayedTrigger.entityId() + " for delayed event")))
        )
        .flatMap(delayedTriggerAndEventLog -> {
          DelayedTrigger<?> delayedTrigger = delayedTriggerAndEventLog.getT1();
          EventLog eventLog = delayedTriggerAndEventLog.getT2();
          if (eventLog.events().getLast().eventNumber() + 1 != delayedTrigger.eventNumber()) {
            Debug.log("Deleting scheduled event: Event number (" + delayedTrigger.eventNumber() + ") != event log's last number (" + eventLog.events().getLast().eventNumber() + ") + 1");
            // Race! The state has already been resolved by another worker or incoming request. Which is OK!
            return storage.deleteDelayedTrigger().execute(delayedTrigger.entityId(), delayedTrigger.eventNumber(), delayedTrigger.nextAttemptAt()).map(_ -> WorkerStatus.Ok);
          }
          Debug.log("Delayed trigger eventNumber: " + delayedTrigger.eventNumber() + ", log's last event number: "
              + eventLog.lastEventNumber());
          var currentState = traversers.get(delayedTrigger.entityType()).currentState(eventLog);
          if (currentState == null)
            return Mono.error(new RuntimeException(
                "Invalid event log: " + eventLog.events().stream().map(Event::typeName).collect(joining(","))));
          return fire(delayedTrigger, eventLog)
              .flatMap(processResult -> switch (processResult) {
                    // State is resolved and delayed trigger already deleted by the change triggered by this event.
                    case Accepted<?> _ -> Mono.just(WorkerStatus.Ok);
                    case Completed<?> _ -> Mono.just(WorkerStatus.Ok);
                    case Rejected<?> rejected -> rejected(delayedTrigger, rejected.exception());
                    case ProcessResult<?> r -> Mono.error(new IllegalStateException("Unexpected result of firing a delayed trigger: " + r));
                  }
              )
              // The event of the trigger's number was stored by another transaction first: by another instance which
              // fired the trigger too, or by an event which replaced it, such as the outcome of an action racing its
              // timeout. Either way the trigger is done with, as when its event isn't stored (TriggerFiredElsewhere),
              // so it is not a failure. The conflict may be reported for a later event the trigger's transition stores
              // on the entity, which exists only if the trigger's own does.
              .onErrorResume(
                  e -> e instanceof EventAlreadyExists exists && exists.isOfOrAfter(delayedTrigger.entityType(), delayedTrigger.entityId(), delayedTrigger.eventNumber()),
                  e -> {
                    Debug.log("The event of delayed trigger " + delayedTrigger + " was stored by another transaction first");
                    return Mono.just(WorkerStatus.Ok);
                  }
              )
              // An event the transition triggered was rejected, and the transition doesn't handle the rejection
              .onErrorResume(RejectedEvent.class, e -> rejected(delayedTrigger, e))
              .contextWrite(Correlation.contextOf(delayedTrigger.correlationId()));
        })
        // Another instance fired the trigger first, which is expected when several poll, so not a failure
        .onErrorResume(TriggerFiredElsewhere.class, e -> {
          Debug.log(e.getMessage());
          return Mono.just(WorkerStatus.Ok);
        })
        .doOnError(e -> { if (listener != null) listener.processNextDelayedTriggerFailed(e); })
        .onErrorReturn(WorkerStatus.Error)
        .switchIfEmpty(Mono.just(WorkerStatus.Empty));
  }

  /// Deletes a delayed trigger whose event was rejected, by the state of its entity or as an event its transition
  /// triggered was rejected, and the transition doesn't handle the rejection. That is the model's choice, not a
  /// failure, so the trigger isn't fired again, and the listener is told that it was rejected. The trigger is the one
  /// the worker took, by the deadline taking it gave it, not one which replaced it since with the same number, or which
  /// another instance has taken again.
  private Mono<WorkerStatus> rejected(DelayedTrigger<?> delayedTrigger, RejectedEvent rejection) {
    Debug.log("Delayed trigger " + delayedTrigger + " is deleted, as its event was rejected: " + rejection.getMessage());
    return storage.deleteDelayedTrigger()
        .execute(delayedTrigger.entityId(), delayedTrigger.eventNumber(), delayedTrigger.nextAttemptAt())
        .filter(deleted -> deleted > 0)
        .doOnNext(_ -> {
          if (listener != null)
            listener.triggerRejected(
                delayedTrigger.correlationId(),
                delayedTrigger.entityType(),
                delayedTrigger.entityId(),
                delayedTrigger.eventType(),
                rejection
            );
        })
        .thenReturn(WorkerStatus.Ok);
  }

  public sealed interface ProcessResult<T> permits Accepted, Completed, IdExists, Pending, Rejected, UnknownId {

    record Completed<T>(ProcessResult<?> choiceResult, UUID entityId, int eventNumber, EntityType entityType) implements ProcessResult<T> {
      public Completed<T> completed() {return this;}
    }

    /// @param severity the severity declared on the transition which accepted the event. The trigger which fired the
    ///                 transaction, if any, is on its first step, see [InputStep#triggerType()].
    record Accepted<T>(Event<T> event, EntityType entityType, Severity severity) implements ProcessResult<T> {
      public Accepted<T> accepted() {return this;}
    }

    record Rejected<T>(EventType<?, T> eventType, RejectedEvent exception, AtomicBoolean handled) implements ProcessResult<T> {

      public Accepted<T> accepted() {
        Debug.log("accepted() called on ProcessResult.Rejected");
        throw exception;
      }

      public Rejected<T> rejected() {return this;}

      @Override
      public boolean isRejected() {
        handled.set(true);
        return true;
      }

      public boolean isHandled() {
        return handled.get();
      }
    }

    /// An id event not stored, as its id exists
    ///
    /// @param idEvent the id event not stored
    /// @param log     the event log of the entity having the id
    record IdExists<T>(EventType<?, T> eventType, Event<?> idEvent, EventLog log) implements ProcessResult<T> {

      public IdExists<T> idExists() {return this;}
    }

    record UnknownId<T>(EventType<?, T> eventType, UnknownEntity exception) implements ProcessResult<T> {

      public UnknownId<T> unknownId() {return this;}
    }

    record Pending<T, I, O>(EventTrigger<T, I, O> trigger, T inputData, CircularChange exception) implements ProcessResult<O> {

      @Override
      public Pending<?, ?, O> pending() {
        return this;
      }
    }

    static <T> Completed<T> completed(ProcessResult<?> choiceResult, UUID entityId, int eventNumber, EntityType entityType) {
      return new Completed<>(choiceResult, entityId, eventNumber, entityType);
    }

    default boolean isCompleted() {
      return this instanceof Completed;
    }

    default Completed<T> completed() {
      throw new IllegalStateException("Result is " + this);
    }

    static <T> Accepted<T> accepted(Event<T> event, EntityType entityType) {
      return new Accepted<>(event, entityType, Severity.Info);
    }

    static <T> Accepted<T> accepted(Event<T> event, EntityType entityType, Severity severity) {
      return new Accepted<>(event, entityType, severity);
    }

    default boolean isAccepted() {
      return this instanceof Accepted;
    }

    default Accepted<T> accepted() {
      throw new IllegalStateException("Result is " + this);
    }

    static <T> Rejected<T> rejected(EventType<?, T> eventType, RejectedEvent exception) {
      return new Rejected<>(eventType, exception, new AtomicBoolean());
    }

    default boolean isRejected() {
      return this instanceof Rejected;
    }

    default Rejected<T> rejected() {
      throw new IllegalStateException("Result is " + this);
    }

    static <T> IdExists<T> idExists(EventType<?, T> eventType, Event<?> idEvent, EventLog log) {
      return new IdExists<>(eventType, idEvent, log);
    }

    default boolean isIdExists() {
      return this instanceof IdExists;
    }

    default IdExists<T> idExists() {
      throw new IllegalStateException("Result is " + this);
    }

    static <T> UnknownId<T> unknownId(EventType<?, T> eventType, UnknownEntity exception) {
      return new UnknownId<>(eventType, exception);
    }

    default boolean isPending() {
      return this instanceof Pending;
    }

    default Pending<?, ?, T> pending() {
      throw new IllegalStateException("Result is " + this);
    }

    static <T, I, O> Pending<T, I, O> pending(EventTrigger<T, I, O> trigger, T inputData, CircularChange exception) {
      return new Pending<>(trigger, inputData, exception);
    }

    default boolean isUnknownId() {
      return this instanceof UnknownId;
    }

    default UnknownId<T> unknownId() {
      return (UnknownId<T>) this;
    }

  }

  /// The stored events of the entity. Without a database no entity is stored, so it is unknown.
  private Mono<EventLog> eventLogByEntityId(EntityType entityType, UUID entityId) {
    if (storage == null)
      return Mono.error(new UnknownEntity(entityType, entityId));
    return storage.eventsByEntityId().execute(entityType, eventTypesByEntityType.get(entityType), entityId);
  }

  /// Triggers the event of a trigger without input, as [#onEvent(Immediate, Object)]
  public <O> Flux<Event<?>> onEvent(Immediate<Void, Void, O> eventTrigger) {
    return onEvent(eventTrigger, null);
  }

  /// Triggers the event with the correlation id the trigger gives the input (see
  /// [EventTrigger#correlationId(Object)]). Fails with an [IllegalArgumentException] if the state machine doesn't run
  /// the entity type triggered on, the same instance (see [#runs(EntityType)]).
  ///
  /// Not to be called from a transition, by an assembler, a data adapter or an action: an event for another entity is
  /// triggered by the transition, or by the transition of the action's outcome, and a transition may be calculated
  /// several times for one event (see the docs on event triggers).
  public <T, I, O> Flux<Event<?>> onEvent(Immediate<T, I, O> eventTrigger, T input) {
    return onEventWithin(eventTrigger, input, null);
  }

  /// Triggers the event as [#onEvent(Immediate, Object)], for a caller which waits for the events no longer than the
  /// timeout, e.g. that of the response to an HTTP request. A rejection of an event the processing triggers, which may
  /// be accepted shortly (see [RejectedEvent#canRetry()]), is retried until a second before the timeout passes, if that
  /// is sooner than otherwise, so that the transition handles the rejection before the caller gives up, instead of the
  /// caller timing out. With a timeout of a second or less, the rejection is handled at once. So is the processing of
  /// the outcome of an action the event triggers, whose events reach the caller too, if the caller is still waiting
  /// when the outcome is processed: its timeout hasn't passed, and the returned flux hasn't ended, e.g. been cancelled
  /// after the event the caller waited for. The random delay before a processing is done again as another transaction
  /// stored an event first is drawn from the time the caller has left. The timeout itself is up to the caller: the
  /// events aren't cut off when it passes. A null timeout fails the returned flux with a [NullPointerException], and a
  /// negative one with an [IllegalArgumentException].
  public <T, I, O> Flux<Event<?>> onEvent(Immediate<T, I, O> eventTrigger, T input, Duration timeout) {
    if (timeout == null)
      return Flux.error(new NullPointerException("timeout"));
    if (timeout.isNegative())
      return Flux.error(new IllegalArgumentException("The timeout " + timeout + " is negative"));
    return onEventWithin(eventTrigger, input, timeout);
  }

  /// Triggers the event, retrying a rejection which may be accepted shortly for at most [#MAX_RETRY_DURATION], or
  /// until [#RETRY_MARGIN] before the caller's timeout, if it gave one and that is sooner
  private <T, I, O> Flux<Event<?>> onEventWithin(Immediate<T, I, O> eventTrigger, T input, @Nullable Duration timeout) {
    EntityType target = eventTrigger.entityType();
    if (target != null && !(target instanceof EntityTypeGroup) && !runs(target))
      return Flux.error(resolved.notRun(target, "the state machine"));
    return Flux.defer(() -> {
      long now = System.nanoTime();
      if (timeout == null)
        return Flux.defer(() -> onEvent(eventTrigger.correlationId(input), eventTrigger, input, null))
            // Outside the retry of the event on the event number, so its attempts share the deadline. Not bounded by
            // the deadline of another caller, whose context this one isn't called in anyway.
            .contextWrite(ctx -> ctx.delete(CALLER_DEADLINE).put(RETRY_DEADLINE, now + MAX_RETRY_DURATION.toNanos()));
      // Longer timeouts make no difference to the retries, and would overflow
      Duration callerTimeout = timeout.compareTo(MAX_CALLER_TIMEOUT) < 0 ? timeout : MAX_CALLER_TIMEOUT;
      Duration retryDuration = callerTimeout.minus(RETRY_MARGIN);
      var caller = new CallerDeadline(now + callerTimeout.toNanos());
      return Flux.defer(() -> onEvent(eventTrigger.correlationId(input), eventTrigger, input, null))
          .contextWrite(ctx -> ctx
              .put(CALLER_DEADLINE, caller)
              .put(RETRY_DEADLINE, now + Math.clamp(retryDuration.toNanos(), 0, MAX_RETRY_DURATION.toNanos())))
          // The caller no longer waits once its flux ends, so that the outcomes processed after that aren't bounded
          .doFinally(_ -> caller.subscribed().set(false));
    });
  }

  /// The deadline of the retries of the processing of the outcome of an action, starting now: [#MAX_RETRY_DURATION]
  /// from now, or [#RETRY_MARGIN] before the deadline of the caller whose event triggered the action (see
  /// [#CALLER_DEADLINE]), if that is sooner and the caller is still waiting. Once the caller has given up or has its
  /// events, the outcome is retried as long as any other.
  static long outcomeRetryDeadline(long now, @Nullable CallerDeadline caller) {
    long deadline = now + MAX_RETRY_DURATION.toNanos();
    if (caller == null || !caller.isWaiting(now))
      return deadline;
    long beforeCaller = caller.deadline() - RETRY_MARGIN.toNanos();
    return beforeCaller - deadline < 0 ? beforeCaller : deadline;
  }

  /// Whether the state machine runs the entity type, the same instance as it was given or found. Another instance
  /// with its id isn't, as it may differ, e.g. be created from other configuration. The entity types run are given by
  /// [#entityTypes()].
  public boolean runs(EntityType entityType) {
    return resolved.runs(entityType);
  }

  private <T, I, O> Flux<Event<?>> onEvent(
      String correlationId,
      EventTrigger<T, I, O> eventTrigger,
      T input,
      @Nullable EventReference triggerEvent
  ) {
    Debug.log("onEvent " + correlationId + " " + eventTrigger.eventType().name());
    I adaptedInput = eventTrigger.data().apply(input);
    // A fired stored trigger is deleted by the change of its event
    TriggerType triggerType = switch (eventTrigger) {
      case ByDelayed<?, ?> _ -> TriggerType.DELAYED;
      case ByConditional<?, ?> _ -> TriggerType.CONDITIONAL;
      case Immediate<?, ?, ?> _, Conditional<?, ?, ?> _ -> null;
    };
    UUID triggerId = eventTrigger instanceof ByConditional<?, ?> byConditional ? byConditional.id() : null;
    // Each attempt reads the event log again, so an attempt which failed on the event number, as another instance
    // appended an event to the entity first, is calculated again from the new event log. Each has a response sink of
    // its own too. A failed attempt emits nothing to its sink today, as events are emitted only once they are stored,
    // but with a sink of its own a later attempt can't pass on events of one which failed, wherever they are emitted.
    return Flux.defer(() -> {
          Many<Event<?>> responseSink = Sinks.many().unicast().onBackpressureBuffer();
          return eventLog(eventTrigger, input, null)
              .onErrorMap(UnknownEntity.class, e -> new RejectedEvent(eventTrigger.eventType(), e))
              .flatMapMany(log ->
                  onEvent(correlationId, eventTrigger.eventType(), adaptedInput, log, null, triggerType, triggerId, triggerEvent)
                      .contextWrite(ctx -> ctx.put(RESPONSE_SINKS, withSink(responseSinks(ctx), log.entityId(), responseSink)))
                      // An event its entity's state rejects fails the call, as nothing is emitted to the sink then
                      .flatMap(result -> result instanceof Rejected<?> rejected ? Mono.error(rejected.exception()) : Mono.empty())
                      .thenMany(responseSink.asFlux())
              );
        })
        .retryWhen(retry())
        .switchIfEmpty(Flux.error(new RuntimeException("onEvent: No response")));
  }

  private <I> Mono<ProcessResult<?>> onEvent(
      String correlationId,
      InputEvent<I> inputEvent,
      EventLog eventLog,
      TransitionStep<?> requestStep
  ) {
    return onEvent(correlationId, inputEvent.eventType(), inputEvent.data(), eventLog, requestStep, null, null, null);
  }

  /// The changes to store, collected from the last step to the first. A delayed event is numbered after the event of
  /// the transition triggering it, if that is stored, and with its number otherwise, which the next event stored on the
  /// entity takes: it fires unless another event is stored first. The event of the transition, or of the one it
  /// chooses, is the first one accepted on the entity after the delayed trigger, as the events it triggers on its own
  /// entity are calculated after it.
  private List<Change> changes(TransitionStep<?> tail) {
    ArrayList<Change> changes = new ArrayList<>();
    var nextEvents = new HashMap<EntityKey, Event<?>>();
    for (var c = tail; c != null; c = c.previous()) {
      switch (c) {
        case OutputStep<?> occ
            when occ.stepOutput().isAccepted() && !(occ.previous() instanceof ChoiceStep<?>) -> {
          var accepted = occ.stepOutput().accepted();
          nextEvents.put(new EntityKey(accepted.entityType().id(), accepted.event().entityId()), accepted.event());
          changes.add(Change.fromAcceptedEvent(accepted.entityType(), accepted.event(), accepted.severity()));
        }
        case OutputStep<?> _ -> {}
        case DelayedTriggerStep<?, ?> dtcc -> changes.add(Change.fromDelayedEvent(numbered(dtcc.delayedEvent(), nextEvents)));
        case ConditionalTriggerStep<?, ?> ctcc -> changes.add(Change.fromConditionalTrigger(ctcc.conditionalTrigger()));
        case AssembleStep<?> _ -> {}
        case ChoiceStep<?> _ -> {}
        case InputStep<?> _ -> {}
        case TriggerStep<?, ?> _ -> {}
        case PendingStep<?, ?, ?> _ -> {}
        case RejectedStep<?> _ -> {}
        case UnknownIdStep<?> _ -> {}
        case IdExistsStep<?> _ -> {}
        case ActionStep<?, ?> _ -> {}
      }
    }
    return changes;
  }

  /// The delayed event numbered after the event of its transition, the next one accepted on its entity, if that is
  /// stored, or with its number if it isn't
  private static <T> DelayedEvent<T> numbered(DelayedEvent<T> delayedEvent, Map<EntityKey, Event<?>> nextEvents) {
    Event<?> transitionsEvent = nextEvents.get(new EntityKey(delayedEvent.entityType().id(), delayedEvent.entityId()));
    if (transitionsEvent == null)
      return delayedEvent;
    return delayedEvent.withEventNumber(transitionsEvent.eventNumber() + (EventTypes.stored(transitionsEvent.type()) ? 1 : 0));
  }

  /// The action trigger with the log of its entity as the transaction of the action's result reads it, a later one:
  /// with its events as stored, e.g. masked, also those of the same transaction before the transition's, and with the
  /// event of the transition if it is stored, as the next event stored follows one which isn't. An entity of the
  /// session only has its events in the session, as they are.
  private static <T> ActionTrigger<T> withEventAsRead(ActionTrigger<T> actionTrigger, Event<?> event) {
    if (actionTrigger.eventLog().isSessionOnlyWith(event))
      return actionTrigger.withEvent(event);
    var asRead = new ActionTrigger<>(actionTrigger.action(), actionTrigger.data(), actionTrigger.eventLog().asStored(), actionTrigger.triggeredAt());
    return EventTypes.stored(event.type()) ? asRead.withEvent(event.asStored()) : asRead;
  }

  private List<ActionTrigger<?>> actionTriggers(TransitionStep<?> tail) {
    ArrayList<ActionTrigger<?>> actionTriggers = new ArrayList<>();
    OutputStep<?> lastOutput = null;
    for (var c = tail; c != null; c = c.previous()) {
      switch (c) {
        case OutputStep<?> occ -> lastOutput = occ;
        case ActionStep<?, ?> acc -> {
          if (lastOutput != null && lastOutput.stepOutput().isAccepted()) {
            actionTriggers.add(withEventAsRead(acc.actionTrigger(), lastOutput.stepOutput().accepted().event()));
          }
        }
        default -> {}
      }
    }
    return actionTriggers;
  }

  private <I> Mono<ProcessResult<?>> onEvent(
      String correlationId,
      EventType<I, ?> eventType,
      I input,
      EventLog eventLog,
      TransitionStep<?> stage1,
      TriggerType triggerType,
      UUID triggerId,
      @Nullable EventReference triggerEvent
  ) {
    Debug.log(eventLog.entityType().name() + ": onEvent " + eventType.name() + " with log " + eventLog.events().stream().map(Event::typeName).collect(joining(",")));
    var tuple = transitionModel(eventLog, eventType);
    if (tuple.t2() == null) {
      Debug.log("onEvent " + eventType.name() + ": No transition model found");
      return Mono.just(ProcessResult.rejected(
          eventType,
          new RejectedEvent(eventType, eventLog, tuple.t3())
      ));
    }
    if (tuple.t3() != null) {
      Debug.log("onEvent " + eventType.name() + ": Current state: " +  tuple.t3());
    }
    // Deferred, as a retry is a transaction of its own, from a new timestamp
    return Mono.defer(() -> calculateAndStore(
        tuple.t2(),
        new InputStep<>(
            stage1,
            null,
            triggerEvent,
            tuple.t2(),
            tuple.t3(),
            eventLog.lastEventNumber() + 1,
            tuple.t1(),
            ZonedDateTime.now(clock),
            correlationId,
            input,
            this,
            new Transaction(),
            triggerType,
            triggerId
        )
    ));
  }

  /// Tells the listener that the transition from the input step failed, unless it was told of the failure already, by
  /// the transition triggered by this one which it was thrown in
  void transitionFailed(InputStep<?> inputStep, Throwable failure) {
    // Not a rejection of a triggered event which is retried
    if (failure instanceof RejectedEvent rejected && rejected.canRetry())
      return;
    if (listener != null && inputStep.transaction().isNewFailure(failure))
      listener.transitionFailed(
          inputStep.correlationId(),
          inputStep.log().entityType(),
          inputStep.log().entityId(),
          inputStep.transitionModel().eventType(),
          failure
      );
  }

  /// Calculates the changes of the transition from its input step and stores them. If an id of the changes is found to
  /// exist, the changes are calculated again from the first trigger of the id, with the id existing as the result of
  /// triggering it. The steps before the trigger are not executed again, as the transaction has their results.
  private <I, O> Mono<ProcessResult<?>> calculateAndStore(TransitionModel<I, O> transitionModel, InputStep<I> initial) {
    return transitionModel.calculate(initial)
        .flatMap(this::calculatePendingChanges)
        .flatMap(output -> switch (finalResult(output)) {
          case Accepted<?> _, Completed<?> _ -> storeChanges(initial.timestamp(), initial.correlationId(), output)
              .thenReturn(output.stepOutput());
          case Rejected<?> r -> transitionModel.rejectModel() == null ? Mono.error(r.exception()) :
              transitionModel.rejectModel().calculate(
                  new InputStep<>(
                      null,
                      null,
                      null,
                      transitionModel,
                      initial.from(),
                      initial.eventNumber(),
                      initial.log(),
                      initial.timestamp(),
                      initial.correlationId(),
                      tuple(
                          initial.input(),
                          initial.log().entityType(),
                          transitionModel.eventType(),
                          r.exception.getMessage()
                      ),
                      this,
                      initial.transaction()
                  )
              )
              .flatMap(rejectChanges -> rejectChanges.stepOutput().isAccepted() ?
                  storeChanges(initial.timestamp(), initial.correlationId(), rejectChanges).thenReturn(rejectChanges.stepOutput()) :
                  Mono.error(new RuntimeException(
                      "Failed to handle rejected event: " + rejectChanges.stepOutput() + " (original: "
                      + output.stepOutput() + ")"))
              );
          case ProcessResult<?> r -> Mono.error(new RuntimeException("onEvent: " + r));
        })
        .onErrorResume(
            IdEventAlreadyExists.class,
            e -> storage.eventsByIdEvent().execute(e.idEvent().type(), e.idEvent().getMarshalledData())
                .switchIfEmpty(Mono.error(e))
                .doOnNext(_ -> Debug.log("onEvent " + transitionModel.eventType().name() + ": " + e.getMessage()))
                .flatMap(log -> initial.transaction().recomputeWith(ProcessResult.idExists(e.idEvent().type(), e.idEvent(), log)) ?
                    calculateAndStore(transitionModel, initial) :
                    // The id event would be calculated the same again
                    Mono.error(e)
                )
        );
  }

  /// The existing id, if the triggered event is an id event with an id found to exist when storing the changes
  private <I, O> TransitionStep<ProcessResult<O>> idExists(EventTrigger<?, I, O> eventTrigger, TransitionStep<?> tail, I data) {
    if (!(eventTrigger.entityType() instanceof IdEntityType))
      return null;
    EventType<I, O> type = eventTrigger.eventType();
    return tail.inputStep().transaction().existingIds().stream()
        .filter(existing -> existing.idEvent().type().id().equals(type.id())
            && Arrays.equals(existing.idEvent().getMarshalledData(), type.inputDataType().marshal(data)))
        .findFirst()
        .map(existing -> new IdExistsStep<>(tail, ProcessResult.idExists(type, existing.idEvent(), existing.log())))
        .orElse(null);
  }

  private ProcessResult<?> finalResult(TransitionStep<? extends ProcessResult<?>> tail) {
    for (TransitionStep<?> current = tail; current != null; current = current.previous()) {
      if (current instanceof RejectedStep<?> p && !p.stepOutput().isHandled()) return p.stepOutput();
    }
    return tail.stepOutput();
  }

  private Mono<TransitionStep<? extends ProcessResult<?>>> calculatePendingChanges(TransitionStep<? extends ProcessResult<?>> tail) {
    List<PendingStep<?, ?, ?>> pendingChanges = new ArrayList<>();
    for (TransitionStep<?> current = tail; current != null; current = current.previous()) {
      if (current instanceof PendingStep<?, ?, ?> p) pendingChanges.add(p);
    }
    Mono<TransitionStep<? extends ProcessResult<?>>> result = Mono.just(tail);
    for (var p : pendingChanges) {
      result = result.flatMap(r -> calculatePendingChange(p, r));
    }
    return result;
  }

  private <T, I, O> Mono<? extends TransitionStep<? extends ProcessResult<?>>> calculatePendingChange(PendingStep<T, I, O> p, TransitionStep<?> previous) {
    return calculateTriggeredEvent(
        p.stepOutput().trigger(),
        previous,
        p.stepOutput().inputData(),
        true,
        new EventReference(p.inputStep().log().entityId(), p.inputStep().eventNumber())
    );
  }


  /// The current state of the selected entity. Completes empty if the entity does not exist.
  /// Fails with an [IllegalArgumentException] if the state machine doesn't run the entity type, the same instance
  /// (see [#runs(EntityType)]).
  public Mono<State> onStatus(EntitySelector entitySelector, EntityType entityType) {
    if (!runs(entityType))
      return Mono.error(resolved.notRun(entityType, "the state machine"));
    return eventLog(entitySelector, entityType, null)
        .map(log -> traversers.get(entityType).currentState(log))
        .onErrorResume(UnknownEntity.class, _ -> Mono.empty());
  }

  private <T> Mono<ProcessResult<?>> fire(ConditionalTrigger<T> conditionalTrigger) {
    return fire(conditionalTrigger, conditionalTrigger.type());
  }

  /// Fires the conditional trigger on the entity it selects. The trigger is deleted with the change of its event. The
  /// event is processed again on the new log if another transaction appended an event to one of its entities first
  /// (see [#retry()]).
  private <T, O> Mono<ProcessResult<?>> fire(ConditionalTrigger<T> conditionalTrigger, EventType<T, O> eventType) {
    var eventTrigger = new ByConditional<>(
        conditionalTrigger.id(),
        eventType,
        conditionalTrigger.data(),
        conditionalTrigger.entityId(),
        conditionalTrigger.entityType(),
        conditionalTrigger.correlationId()
    );
    String correlationId = eventTrigger.correlationId(null);
    return Mono.defer(() -> eventLog(eventTrigger, null, null)
            .onErrorMap(UnknownEntity.class, e -> new RejectedEvent(eventType, e))
            .flatMap(log -> onEvent(
                correlationId,
                eventType,
                eventTrigger.data().apply(null),
                log,
                null,
                TriggerType.CONDITIONAL,
                conditionalTrigger.id(),
                conditionalTrigger.triggerEvent()
            ))
        )
        .retryWhen(retry())
        .contextWrite(Correlation.contextOf(conditionalTrigger.correlationId()));
  }

  /// Fires the waiting conditional triggers whose conditions are now met, each in a transaction which deletes it with
  /// the change of its event. Ok if an event was fired, otherwise Empty (or Error). A trigger whose event was rejected,
  /// and not handled by the transition, is deleted (see [#rejected(ConditionalTrigger, RejectedEvent)]).
  Mono<WorkerStatus> fireConditionalTriggers() {
    return storage.conditionalTriggers().execute(MAX_CONDITIONAL_TRIGGERS_PER_POLL)
        .doOnNext(t -> Debug.log("fireConditionalTriggers() found trigger: " + t))
        .concatMap(trigger -> fire(trigger)
            .flatMap(result -> result instanceof Rejected<?> rejected ?
                rejected(trigger, rejected.exception()) :
                Mono.just(true)
            )
            // An event the transition triggered was rejected, and the transition doesn't handle the rejection
            .onErrorResume(RejectedEvent.class, e -> rejected(trigger, e))
            .onErrorResume(e -> {
              if (e instanceof TriggerFiredElsewhere)
                // Another instance fired it first, which is expected when several poll
                Debug.log("Conditional trigger " + trigger.type().name() + " on " + trigger.entityId() + " was fired by another transaction first");
              else
                Debug.log("Failed to fire conditional trigger " + trigger.type().name() + " on " + trigger.entityId(), e);
              return Mono.just(false);
            })
        )
        // Every trigger of the poll is fired, not just the first
        .reduce(false, Boolean::logicalOr)
        .map(fired -> fired ? WorkerStatus.Ok : WorkerStatus.Empty)
        .onErrorReturn(WorkerStatus.Error);
  }

  /// Deletes a conditional trigger whose event was rejected, by the state of its entity or as an event its transition
  /// triggered was rejected, and the transition doesn't handle the rejection. That is the model's choice, not a
  /// failure, so the trigger isn't fired again, and the listener is told that it was rejected, unless another instance
  /// deleted it first.
  private Mono<Boolean> rejected(ConditionalTrigger<?> conditionalTrigger, RejectedEvent rejection) {
    Debug.log("Conditional trigger " + conditionalTrigger + " is deleted, as its event was rejected: " + rejection.getMessage());
    return storage.deleteConditionalTrigger().execute(conditionalTrigger.id())
        .filter(deleted -> deleted > 0)
        .doOnNext(_ -> {
          if (listener != null)
            listener.triggerRejected(
                conditionalTrigger.correlationId(),
                conditionalTrigger.entityType(),
                conditionalTrigger.entityId(),
                conditionalTrigger.type(),
                rejection
            );
        })
        .thenReturn(false);
  }

  private <T, I, O> Mono<EventLog> eventLog(
      EventTrigger<T, I, O> eventTrigger,
      T inputData,
      TransitionStep<?> transitionStep
  ) {
    return eventLog(eventTrigger.entitySelector().apply(inputData), eventTrigger.entityType(), transitionStep);
  }

  private <I> Mono<EventLog> eventLog(
      EntitySelector entitySelector,
      EntityType entityType,
      @Nullable TransitionStep<?> transitionStep
  ) {
    if (entityType instanceof EntityTypeGroup && !(entitySelector instanceof ByIdFromSession))
      throw new IllegalArgumentException("An entity of the group " + entityType.name() + " can only be identified by the session");
    return switch (entitySelector) {
      case EntitySelector.ByIdFromSession _ -> {
        EventLog log = logFromSteps(transitionStep, entityType);
        // The entity type of the session's entity, which is not the target if that is a group
        EntityType sessionsType = log.entityType();
        UUID id = log.entityId();
        log = logFromNestedChanges(id, sessionsType, transitionStep);
        if (log == null) yield eventLogByEntityId(sessionsType, id);
        else yield Mono.just(log);
      }
      case ById s -> {
        UUID entityId = s.id();
        yield switch (s.creationMode()) {
          case NeverCreate -> Mono.justOrEmpty(logFromNestedChanges(entityId, entityType, transitionStep))
              .switchIfEmpty(Mono.defer(() -> eventLogByEntityId(entityType, entityId)));
          case CreateIfNotExists -> Mono.justOrEmpty(logFromNestedChanges(entityId, entityType, transitionStep))
              .switchIfEmpty(Mono.defer(() -> eventLogByEntityId(entityType, entityId)))
              .onErrorResume(UnknownEntity.class, _ -> Mono.just(emptyEventLog(entityType, entityId)));
          case AlwaysCreate -> Mono.just(emptyEventLog(entityType, s.id()));
        };
      }
      case ByIdEvent<?> s -> eventLog(s, entityType, transitionStep);
      case ByLastIndexed<?> s -> eventLog(s, entityType);
      case ByLastReferencing s -> eventLog(s, entityType);
      case EntitySelector s -> throw new IllegalStateException("Unexpected value: " + s);
    };
  }

  private <T> Mono<EventLog> eventLog(ByIdEvent<T> selector, EntityType entityType, TransitionStep<?> transitionStep) {
    // Without a database no entity is stored, so none has the id
    Mono<EventLog> log = storage == null ? Mono.empty() :
        storage.eventsByIdEvent().execute(selector.type(), selector.type().outputDataType().marshal(selector.id()))
            .filter(l -> l.entityType().equals(entityType));
    return switch (selector.creationMode()) {
      case NeverCreate -> log.switchIfEmpty(Mono.defer(() -> selector.fallback() != null ?
          eventLog(selector.fallback(), entityType, transitionStep) :
          Mono.error(new UnknownEntity(entityType, selector.type(), selector.id()))
      ));
      case CreateIfNotExists -> log.switchIfEmpty(Mono.fromSupplier(() -> emptyEventLog(entityType)));
      case AlwaysCreate -> Mono.just(emptyEventLog(entityType));
    };
  }

  @SuppressWarnings("unchecked")
  private <G> Mono<EventLog> eventLog(ByLastIndexed<G> selector, EntityType entityType) {
    if (!(selector.type().outputDataType() instanceof GroupedDataType<?, ?> dataType))
      throw new IllegalArgumentException("Data type of index event type " + selector.type().name() + " is not grouped");
    // Without a database no entity is stored, so the group has no index events
    Mono<EventLog> log = storage == null ? Mono.empty() : storage.eventsByLastIndexEvent().execute(
        entityType,
        eventTypesByEntityType.get(entityType),
        selector.type().id(),
        ((GroupedDataType<?, G>) dataType).marshalGroup(selector.group()),
        selector.position()
    );
    return switch (selector.creationMode()) {
      case NeverCreate -> log.switchIfEmpty(Mono.error(() -> new EntityGroupNotInitialised(entityType, selector.type(), selector.group())));
      case CreateIfNotExists -> log.switchIfEmpty(Mono.fromSupplier(() -> emptyEventLog(entityType)));
      case AlwaysCreate -> throw new IllegalStateException("Unexpected value: " + selector.creationMode());
    };
  }

  /// The entity of the entity type created last of those referencing the id, by entity id if they were created at the
  /// same time, as entity ids are time-ordered
  private Mono<EventLog> eventLog(ByLastReferencing selector, EntityType entityType) {
    // Without a database no entity is stored, so none references the id
    Flux<EventLog> referencing = storage == null ? Flux.empty() : storage.entitiesByIndex().execute(selector.id(), selector.type());
    return referencing
        .filter(log -> log.entityType().equals(entityType))
        .reduce((a, b) -> Comparator.comparing(EventLog::created).thenComparing(EventLog::entityId).compare(a, b) >= 0 ? a : b)
        .switchIfEmpty(Mono.error(() -> new UnknownEntity(entityType, selector.type(), selector.id())));
  }

  /// The log of the entity of the entity type the session has, as it was given to its transition, searched in the
  /// transaction of the step and then in the transactions of the session before it, each walked once. The transactions
  /// of a session are linked by the first step of each, which refers to the tail of the one before.
  private EventLog logFromSteps(TransitionStep<?> context, EntityType entityType) {
    for (var transaction = context; transaction != null; transaction = previousTransaction(transaction)) {
      for (var c = transaction; c != null; c = c.previous()) {
        if (c instanceof InputStep<?> i && EntityTypeGroup.targets(entityType, i.log().entityType()))
          return i.log();
      }
    }
    throw new NoSuchElementException(entityType.name() + " not found in transition step");
  }

  /// The log of the entity as the session has it, with the events accepted in the transaction of the step, or, for an
  /// entity of the session only, in the transactions of the session before it, or null if the session has no events of
  /// it. A stored entity is otherwise read from the database, as an earlier transaction's events of it may have been
  /// followed by those of other sessions. An id entity or index entity has the same entity id as its entity, so the
  /// entity type is matched too.
  private EventLog logFromNestedChanges(UUID entityId, EntityType entityType, TransitionStep<?> transitionStep) {
    var found = inTransaction(entityId, entityType, transitionStep);
    if (found.log() != null || !hasEntitiesOfTheSessionOnly(entityType))
      return found.log();
    while (found.previousTransaction() != null) {
      found = inTransaction(entityId, entityType, found.previousTransaction());
      if (found.log() != null)
        return found.log().isSessionOnly() ? found.log() : null;
    }
    return null;
  }

  /// What a walk of a transaction found: the log of the entity with the last event accepted on it, or, if it has none,
  /// the tail of the transaction before it in the session, if any
  private record InTransaction(EventLog log, TransitionStep<?> previousTransaction) {}

  /// Walks the transaction of the step once, from its tail, for the last event accepted on the entity
  private static InTransaction inTransaction(UUID entityId, EntityType entityType, TransitionStep<?> transitionStep) {
    for (var c = transitionStep; c != null; c = c.previous()) {
      if (c instanceof OutputStep<?>(TransitionStep<?> previous, ProcessResult<?> stepOutput)
          && stepOutput instanceof Accepted<?>(Event<?> event, EntityType acceptedOn, _)
          && event.entityId().equals(entityId)
          && acceptedOn.equals(entityType)
          && !(previous instanceof ChoiceStep)) {
        EventLog log = c.inputStep().log();
        // An event which is not stored is not in the log of a stored entity, which the next event stored follows. The
        // log the transition was given is the entity's as the transaction has it, without the event, so it is the log,
        // rather than one read from the database.
        return new InTransaction(EventTypes.stored(event.type()) || log.isSessionOnlyWith(event) ? log.withNewEvent(event) : log, null);
      }
    }
    return new InTransaction(null, previousTransaction(transitionStep));
  }

  /// Whether entities of the session only are of the entity type: all of them if it is not stored, and those an event
  /// not stored creates otherwise. An entity type the state machine doesn't have, such as a group, is taken to have
  /// them.
  private boolean hasEntitiesOfTheSessionOnly(EntityType entityType) {
    return !storedOnly.contains(entityType);
  }

  private record EntityKey(UUID entityTypeId, UUID entityId) {
    static EntityKey of(Change change) {
      return new EntityKey(change.entityType().id(), change.entityId());
    }
  }

  /// The entities of the session only among those the transition step accepted events on
  private static Set<EntityKey> sessionOnlyEntities(TransitionStep<?> tail) {
    var keys = new HashSet<EntityKey>();
    for (var c = tail; c != null; c = c.previous()) {
      if (c instanceof OutputStep<?>(TransitionStep<?> previous, ProcessResult<?> stepOutput)
          && stepOutput instanceof Accepted<?>(Event<?> event, EntityType entityType, _)
          && !(previous instanceof ChoiceStep)
          && c.inputStep().log().isSessionOnlyWith(event))
        keys.add(new EntityKey(entityType.id(), event.entityId()));
    }
    return keys;
  }

  /// The changes with the deletion of the stored trigger which fired the event of the transaction, if one did. A
  /// conditional trigger is deleted only by this. A delayed trigger is deleted by the change of an event stored on its
  /// entity too, which deletes the delayed triggers it follows, so this is only needed if no event is stored on it,
  /// e.g. as the transition chosen isn't. It comes first, as a delayed event the transaction triggers on the entity
  /// replaces the trigger.
  private static List<Change> withFiredTrigger(List<Change> changes, TransitionStep<?> tail, Storing storing) {
    InputStep<?> initial = initial(tail);
    if (initial == null || initial.triggerType() == null)
      return changes;
    var entity = new EntityKey(initial.log().entityType().id(), initial.log().entityId());
    if (initial.triggerType() == TriggerType.DELAYED && hasStoredEvent(changes, entity, storing))
      return changes;
    var withDeletion = new ArrayList<Change>(changes.size() + 1);
    withDeletion.add(Change.fromFiredTrigger(
        initial.log().entityType(),
        initial.log().entityId(),
        new Change.FiredTrigger(initial.triggerType(), initial.triggerId(), initial.eventNumber(), initial.transitionModel().eventType().id())
    ));
    withDeletion.addAll(changes);
    return withDeletion;
  }

  private static boolean hasStoredEvent(List<Change> changes, EntityKey entity, Storing storing) {
    return changes.stream().anyMatch(change -> change.newEvent() != null && EntityKey.of(change).equals(entity) && storing.isStored(change));
  }

  /// The changes of the events with an entity id, in the order the events are emitted to the one who triggered the
  /// event: by number, those of the entity type coming first among the changes first, as an id or index entity, which
  /// has the entity id of its entity, follows the entity, and the events with the same number on an entity, of which
  /// all but the last aren't stored, in the order they were calculated, the reverse of the order they are collected in
  private static List<Change> inEmitOrder(List<Change> collected) {
    var position = new IdentityHashMap<Change, Integer>();
    var entityTypeRank = new HashMap<UUID, Integer>();
    for (Change change : collected) {
      position.put(change, position.size());
      entityTypeRank.putIfAbsent(change.entityType().id(), entityTypeRank.size());
    }
    return collected.stream()
        .sorted(Comparator.<Change>comparingInt(change -> change.newEvent().eventNumber())
            .thenComparingInt(change -> entityTypeRank.get(change.entityType().id()))
            .thenComparingInt(change -> -position.get(change)))
        .toList();
  }

  /// The tail of the transaction before that of the step in the session, which the first step of a transaction refers
  /// to, or null if it is the first of the session
  private static TransitionStep<?> previousTransaction(TransitionStep<?> step) {
    InputStep<?> initial = initial(step);
    return initial != null ? initial.stage1() : null;
  }

  /// The first step of the transaction of the step, of the event it calculates
  private static InputStep<?> initial(TransitionStep<?> step) {
    InputStep<?> initial = null;
    for (var c = step; c != null; c = c.previous()) {
      if (c instanceof InputStep<?> i) initial = i;
    }
    return initial;
  }

  /// Which changes of a transaction are stored, by the entities of the session only among those it accepted events on,
  /// and the entity whose transition created each conditional trigger
  private record Storing(Set<EntityKey> sessionOnly, Map<ConditionalTrigger<?>, EntityKey> conditionalTriggerOwners) {

    static Storing of(TransitionStep<?> tail) {
      var owners = new IdentityHashMap<ConditionalTrigger<?>, EntityKey>();
      for (var c = tail; c != null; c = c.previous())
        if (c instanceof ConditionalTriggerStep<?, ?> step)
          owners.put(step.conditionalTrigger(), new EntityKey(step.inputStep().log().entityType().id(), step.inputStep().log().entityId()));
      return new Storing(sessionOnlyEntities(tail), owners);
    }

    /// The entity whose storing decides that of the change: that of its event or delayed event, or, for a conditional
    /// trigger, the entity whose transition created it, whose event it refers to, rather than the one it fires on
    EntityKey owner(Change change) {
      return change.conditionalTrigger() != null ? conditionalTriggerOwners.get(change.conditionalTrigger()) : EntityKey.of(change);
    }

    /// Whether the change is stored. The deletion of the trigger which fired the transaction always is, as the trigger
    /// is stored whatever its entity, which may be one of the session only, e.g. of an entity type not stored, and
    /// would otherwise fire again.
    boolean isStored(Change change) {
      if (change.firedTrigger() != null)
        return true;
      if (sessionOnly.contains(owner(change)))
        return false;
      return change.newEvent() == null || EventTypes.stored(change.newEvent().type());
    }

  }

  /// The changes without the delayed events which a later event stored on their entity in the transaction replaces, as
  /// the event the delayed one is numbered for is taken. The changes are stored from the last calculated to the first,
  /// so such a delayed event would otherwise be stored after the event which replaces it, and be left pending.
  private static List<Change> withoutReplacedDelayedEvents(List<Change> changes, Storing storing) {
    var lastStored = new HashMap<EntityKey, Integer>();
    for (var change : changes)
      if (change.newEvent() != null && storing.isStored(change))
        lastStored.merge(EntityKey.of(change), change.newEvent().eventNumber(), Math::max);
    return changes.stream()
        .filter(change -> change.delayedEvent() == null
            || change.delayedEvent().eventNumber() > lastStored.getOrDefault(EntityKey.of(change), 0))
        .toList();
  }

  /// Fails for two delayed triggers on an entity with the same number in the transaction, e.g. of a transition and one
  /// on an event not stored which it triggers on its own entity, as an entity has at most one pending delayed trigger.
  /// One followed by a later event stored on the entity is left out, as that event replaces it, but of two with the
  /// same number one would quietly replace the other.
  private static void requireAtMostOneDelayedTriggerPerEntity(List<Change> changes) {
    record Key(EntityKey entity, int eventNumber) {}
    var delayed = new HashMap<Key, Change>();
    for (var change : changes) {
      if (change.delayedEvent() == null)
        continue;
      var other = delayed.putIfAbsent(new Key(EntityKey.of(change), change.delayedEvent().eventNumber()), change);
      if (other != null)
        throw new IllegalStateException(String.format(
            "%s and %s are both delayed triggers on %s/%s numbered %d in one transaction, but an entity has at most one " +
                "pending delayed trigger, so one would quietly replace the other",
            other.delayedEvent().type().name(),
            change.delayedEvent().type().name(),
            change.entityType().name(),
            change.entityId(),
            change.delayedEvent().eventNumber()
        ));
    }
  }

  /// Fails for a change which is not stored but would have to be: a delayed or conditional trigger of an entity of the
  /// session only, which fires in a session of its own
  private static void requireStorable(List<Change> changes, Storing storing) {
    requireAtMostOneDelayedTriggerPerEntity(changes);
    for (var change : changes) {
      if (storing.isStored(change))
        continue;
      if (change.delayedEvent() != null || change.conditionalTrigger() != null)
        throw new IllegalStateException(String.format(
            "%s on %s/%s is a delayed or conditional trigger of an entity of the session only, whose events are not " +
                "stored, but it fires in a session of its own",
            change.delayedEvent() != null ? change.delayedEvent().type().name() : change.conditionalTrigger().type().name(),
            change.entityType().name(),
            storing.owner(change).entityId()
        ));
    }
  }

  private void checkCircular(TransitionStep<?> tail, EntityType entityType, UUID entityId, InputEvent<?> inputEvent) {
    for (var c = tail; c != null; c = c.previous()) {
      switch (c) {
        case OutputStep<?> o
            when o.stepOutput().isAccepted() && o.stepOutput().accepted().entityType().equals(entityType): return;
        case InputStep<?> i when i.log().entityType().equals(entityType):
          throw new CircularChange(inputEvent, entityType, entityId);
        default:
      }
    }
  }

  <T, I, O> Mono<TransitionStep<ProcessResult<O>>> calculateTriggeredEvent(
      EventTrigger<T, I, O> eventTrigger,
      TransitionStep<?> tail,
      T data,
      boolean skipCircularCheck,
      EventReference triggerEvent
  ) {
    I adaptedData = eventTrigger.data() != null ? eventTrigger.data().apply(data) : null;
    // The step results in the input step the event is calculated from, or in the step of its id existing
    return tail.inputStep().transaction()
        .step(tail, () -> triggered(eventTrigger, tail, data, adaptedData, skipCircularCheck, triggerEvent))
        .flatMap(triggered -> this.<I, O>calculate(triggered));
  }

  /// The step of the result of a triggered event: the given one, unless it is the input step of a transition,
  /// which the event is then calculated from
  @SuppressWarnings("unchecked")
  private <I, O> Mono<? extends TransitionStep<ProcessResult<O>>> calculate(TransitionStep<?> triggered) {
    return triggered instanceof InputStep<?> initial ?
        ((TransitionModel<I, O>) initial.transitionModel()).calculate((InputStep<I>) initial) :
        Mono.just((TransitionStep<ProcessResult<O>>) triggered);
  }

  /// The input step of the transition calculating the triggered event, or the step of its id existing, if it
  /// is an id event with an id found to exist when storing the changes
  private <T, I, O> Mono<TransitionStep<?>> triggered(
      EventTrigger<T, I, O> eventTrigger,
      TransitionStep<?> tail,
      T data,
      I adaptedData,
      boolean skipCircularCheck,
      EventReference triggerEvent
  ) {
    TransitionStep<ProcessResult<O>> idExists = idExists(eventTrigger, tail, adaptedData);
    if (idExists != null)
      return Mono.just(idExists);
    return Mono.deferContextual(ctx -> {
          // The entity type of the entity, which for a trigger on a group is the entity type of the session's entity
          EntityType entityType = eventTrigger.entityType();
          UUID entityId = null;
          switch (eventTrigger.entitySelector().apply(data)) {
            case ByIdFromSession _ -> {
              try {
                EventLog sessionLog = logFromSteps(tail, entityType);
                entityType = sessionLog.entityType();
                entityId = sessionLog.entityId();
              } catch (NoSuchElementException e) {
                throw new RuntimeException(e.getMessage() + "\nFound in Reactor context:\n" +
                    ctx.stream().map(x -> x.toString()).collect(joining("\n")));
              }
            }
            case ById s -> entityId = s.id();
            default -> {}
          }
          if (!skipCircularCheck && entityId != null) {
            checkCircular(tail, entityType, entityId, new InputEvent<>(eventTrigger.eventType(), adaptedData));
          }
          return Mono.just(ctx);
        }
    ).flatMap(ctx -> {
      return eventLog(eventTrigger, data, tail)
            .map(eventLog -> transitionModel(eventLog, eventTrigger.eventType()))
            .map(tuple -> {
              if (tuple.t2() != null)
                return tuple;
              throw new RejectedEvent(
                  eventTrigger.eventType(),
                  tuple.t1(),
                  tuple.t3(),
                  isTriedAgainLater(ctx) && actionPending(tuple.t1(), tail, ctx)
              );
            })
            .map(tuple -> new InputStep<>(
                null,
                tail,
                triggerEvent,
                tuple.t2(),
                tuple.t3(),
                tuple.t1().lastEventNumber() + 1,
                tuple.t1(),
                tail.inputStep().timestamp(),
                tail.inputStep().correlationId(),
                adaptedData,
                tail.inputStep().stateMachine(),
                tail.inputStep().transaction()
            ));
    });
  }

  /// Whether the event is tried again later if it is rejected but may be accepted shortly, so that the transition
  /// doesn't handle the rejection now: the processing of an event given to onEvent, or of the outcome of an action, is
  /// done again until its deadline (see [#retry()]). Once the deadline has passed, the rejection is handled as any
  /// other. The processing of a worker's trigger has no deadline, so its rejection is handled at once. Told once the
  /// log of the entity is read, as the deadline may pass while it is.
  private static boolean isTriedAgainLater(ContextView ctx) {
    Long retryDeadline = ctx.getOrDefault(RETRY_DEADLINE, null);
    return retryDeadline != null && System.nanoTime() - retryDeadline < 0;
  }

  /// Whether the last event of the entity triggered an action whose timeout, and [#ACTION_TIMEOUT_MARGIN] after it,
  /// hasn't passed since, so that its outcome, or a delayed trigger at the same timeout, e.g. `TimeoutExpired` of an
  /// outbox request, which a worker fires only after the timeout, may change the state of the entity shortly:
  ///
  /// - an action of the entity itself, whose outcome is the entity's next event, or
  /// - an action of an entity it triggered an event on in the same transaction, whose outcome may trigger the entity's
  ///   next event, e.g. the forward action of an outbox request dispatched by a process, whose response triggers the
  ///   success or failure callback on the process. The action is found from the transitions of the other entity's
  ///   type, without reading its log (see [#actionsTriggered]). Its timeout is counted from the entity's last event,
  ///   which has the timestamp of the other entity's event, as both are of the same transaction.
  ///
  /// Not if the entity's log is taken from the transaction or the session, as an action of it runs only after the
  /// transaction is stored. The path of transitions of the last event is found from the log alone (see
  /// [Traverser#path]). A last event which is a rollback, whose rolled back events have no transitions, e.g. of an
  /// earlier version of the application, has no action pending. Whether the outcome is still on its way, or already
  /// processed, isn't known, so an outcome which was processed already is waited for too
  /// ([#429](https://github.com/the-backend-project/backend/issues/429)). Not the action whose outcome is processed, or
  /// which is run, in the context (see [OutcomeOf]), which would wait for itself.
  private boolean actionPending(EventLog log, TransitionStep<?> tail, ContextView ctx) {
    OutcomeOf outcomeOf = ctx.getOrDefault(OUTCOME_OF, null);
    if (log.events().isEmpty() || logFromNestedChanges(log.entityId(), log.entityType(), tail) != null)
      return false;
    ZonedDateTime now = ZonedDateTime.now(clock);
    try {
      Duration since = Duration.between(log.events().getLast().timestamp(), now);
      return traversers.get(log.entityType()).path(log, log.lastEventNumber())
          .map(path -> path.stream()
              .flatMap(transition -> Stream.concat(
                  transition.actions().stream(),
                  transition.triggers().stream().flatMap(trigger -> actionsTriggered(trigger, log.entityType()))
              ))
              .filter(action -> outcomeOf == null || !outcomeOf.isOf(action, log))
              .anyMatch(action -> since.compareTo(action.timeout().plus(ACTION_TIMEOUT_MARGIN)) < 0))
          .orElse(false);
    } catch (RuntimeException e) {
      Debug.log("Can't tell whether an action of the last event of " + log.entityType().name() + " " + log.entityId() + " is pending", e);
      return false;
    }
  }

  /// The actions the transitions of the entity types run by the state machine that the event of the trigger is
  /// triggered on may run, from any state, whose outcomes may trigger an event on an entity of the target's entity
  /// type. None for a delayed or conditional trigger, whose event isn't triggered in the same transaction.
  ///
  /// The outcome of an action isn't declared, so a transition from the state the action's transition takes its entity
  /// to is taken for one of its outcome if no transition triggers its event, as [Replay] does (see
  /// [#triggeredTypes]). The outcome may trigger an event on the target if a transition of it, or of one of its
  /// choices, triggers an event on the target's entity type at once. Which entity it triggers it on isn't known
  /// without the data, so it may be another one of that type.
  private Stream<Action<?>> actionsTriggered(EventTrigger<?, ?, ?> trigger, EntityType target) {
    if (!(trigger instanceof Immediate<?, ?, ?>) || trigger.entityType() == null)
      return Stream.empty();
    return resolved.entityTypes().stream()
        .filter(entityType -> EntityTypeGroup.targets(trigger.entityType(), entityType))
        .flatMap(entityType -> entityType.transitions().entrySet().stream().flatMap(fromState -> fromState.getValue().stream()
            .filter(transition -> transition.eventType().equals(trigger.eventType()))
            .flatMap(TransitionModel::paths)
            .filter(path -> outcomeMayTriggerOn(entityType, stateAfter(fromState.getKey(), path), target))
            .flatMap(List::stream)
            .flatMap(transition -> transition.actions().stream())
        ));
  }

  /// The state an entity in the state is taken to by the path of transitions, whose last one gives the state, unless
  /// it stays in the state it is in
  private static State stateAfter(State from, List<TransitionModel<?, ?>> path) {
    State state = from;
    for (TransitionModel<?, ?> transition : path)
      if (transition.toState() != null)
        state = transition.toState();
    return state;
  }

  /// Whether the outcome of an action of an entity of the entity type in the state may trigger an event on an entity
  /// of the target's entity type at once
  private boolean outcomeMayTriggerOn(EntityType entityType, State state, EntityType target) {
    return entityType.transitions().getOrDefault(state, List.of()).stream()
        .filter(transition -> !triggeredTypes.contains(transition.eventType()))
        .flatMap(TransitionModel::paths)
        .flatMap(List::stream)
        .flatMap(transition -> transition.triggers().stream())
        .anyMatch(outcomeTrigger -> outcomeTrigger instanceof Immediate<?, ?, ?>
            && outcomeTrigger.entityType() != null
            && EntityTypeGroup.targets(outcomeTrigger.entityType(), target));
  }

  /// Processes an event again: up to three times, after up to a second, if another transaction stored an event on one
  /// of its entities first, and as long as its deadline (see [#RETRY_DEADLINE]) hasn't passed, with a growing delay,
  /// if it triggered an event which was rejected but may be accepted shortly ([RejectedEvent#canRetry()]). Only a
  /// processing with a deadline is done again for such a rejection, not that of a worker's trigger, which has none. No
  /// delay goes past the deadline, so the last attempt comes after it, and handles the rejection. A rejection which
  /// may be accepted shortly can come after the deadline too, if it passed while the attempt read the log, which is
  /// done again once at once, for the transition to handle the rejection, not passed on unhandled. For a caller which
  /// gave a timeout and still waits (see [#CALLER_DEADLINE]), the delay after a conflict is drawn from the time it has
  /// left, so that the rejection is handled before the caller gives up (see [#conflictDelay(CallerDeadline, long)]).
  static Retry retry() {
    return Retry.from(signals -> {
      var conflicts = new AtomicInteger();
      var rejections = new AtomicInteger();
      var afterDeadline = new AtomicInteger();
      return signals.concatMap(signal -> Mono.deferContextual(ctx -> {
        Throwable failure = signal.failure();
        Duration delay;
        long left;
        if (failure instanceof RejectedEvent rejected && rejected.canRetry()
            && ctx.getOrDefault(RETRY_DEADLINE, null) instanceof Long deadline
            && ((left = deadline - System.nanoTime()) > 0 || afterDeadline.getAndIncrement() < 1))
          delay = Duration.ofNanos(Math.clamp(left, 0, retryDelay(rejections.getAndIncrement()).toNanos()));
        else if (failure instanceof EventAlreadyExists && conflicts.getAndIncrement() < 3) {
          // Avoid the "Thundering Herd" problem
          delay = conflictDelay(ctx.getOrDefault(CALLER_DEADLINE, null), System.nanoTime());
        }
        else
          return Mono.error(failure);
        Debug.log(System.currentTimeMillis() + ": Retrying (" + (signal.totalRetries() + 1) + ") due to " + failure.getMessage());
        return Mono.delay(delay);
      }));
    });
  }

  /// The delay before a processing is done again as another transaction stored an event first: random, so that the
  /// processings which conflicted don't conflict again, from up to a second. For a caller with a timeout which still
  /// waits (see [#CALLER_DEADLINE]), it is drawn from up to [#RETRY_MARGIN] before its deadline, if that is sooner, so
  /// that the last attempt ends before the caller gives up, or from up to half the time it has left once that is less
  /// than the margin, so that the processings keep apart until then too.
  static Duration conflictDelay(@Nullable CallerDeadline caller, long now) {
    long window = Duration.ofSeconds(1).toNanos();
    if (caller != null && caller.isWaiting(now)) {
      long left = caller.deadline() - now;
      long beforeMargin = left - RETRY_MARGIN.toNanos();
      window = Math.min(window, beforeMargin > 0 ? beforeMargin : left / 2);
    }
    return Duration.ofNanos(window > 0 ? ThreadLocalRandom.current().nextLong(window) : 0);
  }

  /// The delay before retry number `retries + 1` of processing an event which triggered an event rejected for the
  /// state of its entity: at most 500 ms, doubled for each retry before, to at most 2 s, each shortened by up to half,
  /// so that the retries of several events don't come together
  static Duration retryDelay(long retries) {
    return shortenedByUpToHalf(retries < 2 ? 500L << retries : 2000);
  }

  private static Duration shortenedByUpToHalf(long millis) {
    return Duration.ofMillis((long) (millis * (0.5 + 0.5 * ThreadLocalRandom.current().nextDouble())));
  }

  public static class CircularChange extends RuntimeException {

    private final EntityType entityType;
    private final UUID entityId;

    public CircularChange(InputEvent<?> inputEvent, EntityType entityType, UUID entityId) {
      super(String.format(
          "%s on %s/id=%s is circular",
          inputEvent.eventType().name(),
          entityType.name(),
          entityId.toString()
      ));
      this.entityType = entityType;
      this.entityId = entityId;
    }

    public EntityType entityType() {
      return entityType;
    }

    public UUID entityId() {
      return entityId;
    }
  }

  public static class RejectedEvent extends RuntimeException {

    public enum Reason {
      /// No transition for the event from the current state of the entity
      InvalidState,
      /// The event can't be rolled back to the requested event number
      InvalidRollback,
      /// The entity selected by the trigger does not exist
      UnknownEntity
    }

    private final Reason reason;
    private final EventType<?, ?> eventType;
    private final EntityType entityType;
    private final UUID entityId;
    private final State currentState;
    private final boolean canRetry;

    private static String prefixMessage(EventType<?, ?> eventType, EntityType entityType, UUID entityId) {
      return String.format(
          "[%s] on [%s]/%s rejected",
          eventType != null ? eventType.name() : "<no event type>",
          entityType != null ? entityType.name() : "<no entity type>",
          entityId != null ? entityId : "<no entity id>"
      );
    }

    public RejectedEvent(EventType<?, ?> eventType, EventLog eventLog, State currentState) {
      this(eventType, eventLog, currentState, false);
    }

    /// @param canRetry whether the state of the entity is expected to change shortly, so the event may be accepted if
    ///                 it is tried again
    public RejectedEvent(EventType<?, ?> eventType, EventLog eventLog, State currentState, boolean canRetry) {
      super(String.format(
          "%s for state [%s] (%s)",
          prefixMessage(eventType, eventLog.entityType(), eventLog.entityId()),
          currentState != null ? currentState.name() : "<no current state>",
          eventLog.events().stream().map(e -> e.type().name()).collect(joining(", "))
      ));
      this.reason = Reason.InvalidState;
      this.eventType = eventType;
      this.entityType = eventLog.entityType();
      this.entityId = eventLog.entityId();
      this.currentState = currentState;
      this.canRetry = canRetry;
    }

    public RejectedEvent(
        EventType<?, ?> eventType,
        EntityType entityType,
        UUID entityId,
        State currentState,
        int rollbackTo
    ) {
      super(String.format(
          "%s for state [%s]: Can't rollback to event number %d",
          prefixMessage(eventType, entityType, entityId),
          currentState != null ? currentState.name() : "<no current state>",
          rollbackTo
      ));
      this.reason = Reason.InvalidRollback;
      this.eventType = eventType;
      this.entityType = entityType;
      this.entityId = entityId;
      this.currentState = currentState;
      this.canRetry = false;
    }

    RejectedEvent(EventType<?, ?> eventType, UnknownEntity unknownEntity) {
      super(String.format(
          "%s: %s",
          prefixMessage(eventType, unknownEntity.entityType(), unknownEntity.id()),
          unknownEntity.getMessage()
      ));
      this.reason = Reason.UnknownEntity;
      this.eventType = eventType;
      this.entityType = unknownEntity.entityType();
      this.entityId = unknownEntity.id();
      this.currentState = null;
      this.canRetry = false;
    }

    public Reason reason() {
      return reason;
    }

    /// Whether the event is tried again, as it may be accepted shortly: the state of the entity is expected to change,
    /// as its last event, not one of the same transaction, triggered an action whose timeout (see [Action#timeout()]),
    /// and 2 s after it, hasn't passed since the event: the 2 s give a delayed trigger at the same timeout, e.g.
    /// `TimeoutExpired` of an outbox request, time to be fired by a worker and move the entity on. The action is the
    /// entity's own, whose outcome is the entity's next event, or one of an entity the event triggered an event on,
    /// whose outcome may trigger the entity's next event, e.g. the forward action of an outbox request dispatched by a
    /// process. The processing of an event given to [StateMachine#onEvent(Immediate, Object)], or of the outcome of an
    /// action, is then done again, for at most 10 s in all, and the transition triggering the event doesn't handle such a rejection meanwhile. Whether the
    /// outcome is still on its way isn't known, so it is done again for the 10 s too when the outcome won't come, as
    /// it already arrived and was rejected, failed or was dropped (see
    /// [#429](https://github.com/the-backend-project/backend/issues/429)). Never for the processing of a delayed or
    /// conditional trigger fired by a worker, whose rejection the transition handles at once, or else the trigger is
    /// deleted (see [Listener#triggerRejected]).
    public boolean canRetry() {
      return canRetry;
    }

    public EventType<?, ?> eventType() {
      return eventType;
    }

    public EntityType entityType() {
      return entityType;
    }

    public UUID entityId() {
      return entityId;
    }

    /// The state of the entity which rejected the event, if known: none for an unknown entity
    public State currentState() {
      return currentState;
    }
  }

  private <I, O> Tuple3<EventLog, TransitionModel<I, O>, State> transitionModel(
      EventLog eventLog,
      EventType<I, O> eventType
  ) {
    var traverser = traversers.get(eventLog.entityType());
    if (traverser == null) throw new IllegalStateException("No traverser for " + eventLog.entityType().name());
    var currentStateAndTransition = traverser.accept(eventLog, eventType);
    return tuple(eventLog, (TransitionModel<I, O>) currentStateAndTransition.t2(), currentStateAndTransition.t1());
  }

  /// Stores the changes atomically, with the outbox elements of the requests they store. Without a database there are
  /// no changes to store, as the entity types which could store anything are refused (see [#builder(List)]), so a
  /// change fails the transaction rather than being dropped.
  private Flux<ChangeState.OutboxElement> store(ZonedDateTime timestamp, String correlationId, List<Change> changes) {
    if (storage != null)
      return storage.changeState().execute(timestamp, correlationId, changes);
    if (changes.isEmpty())
      return Flux.empty();
    return Flux.error(new IllegalStateException(
        "The state machine has no database, but the transaction has changes to store, of entity types " +
            changes.stream().map(change -> change.entityType().name()).distinct().collect(joining(", "))
    ));
  }

  /// The changes for the listener, in the order they were calculated, which is the reverse of the order they are
  /// collected in, so the accepted events of an entity are in the order of their numbers: the events and the delayed
  /// events and conditional triggers created, not the deletion of the trigger which fired the transaction
  private List<Listener.Change> toListenerFormat(List<Change> changes, Storing storing) {
    return changes.reversed().stream()
        .filter(change -> change.firedTrigger() == null)
        .map(change -> new Listener.Change(
                new Listener.Change.Entity(
                    change.entityType().name(),
                    change.entityId()
                ),
                change.newEvent() != null ? new Listener.Change.Event(
                    change.newEvent().eventNumber(),
                    change.newEvent().type().name(),
                    change.severity(),
                    change.newEvent().timestamp(),
                    storing.isStored(change)
                ) : (change.delayedEvent() != null ? new Listener.Change.DelayedEvent(
                    change.delayedEvent().eventNumber(),
                    change.delayedEvent().type().name(),
                    change.delayedEvent().after()
                ) : null)
            )
        )
        .toList();
  }

  private Mono<Void> storeChanges(
      ZonedDateTime timestamp,
      String correlationId,
      TransitionStep<?> transitionStep
  ) {
    var storing = Storing.of(transitionStep);
    List<Change> changes = withoutReplacedDelayedEvents(withFiredTrigger(changes(transitionStep), transitionStep, storing), storing);
    Debug.log("Changes to store:\n" + changes.stream().map(Object::toString).collect(joining("\n")));
    return Mono.fromRunnable(() -> requireStorable(changes, storing))
        // Refused when stored, after the transition is calculated, so told the listener as a failure of the transition
        .doOnError(e -> {
          InputStep<?> initial = initial(transitionStep);
          if (initial != null)
            transitionFailed(initial, e);
        })
        .thenReturn("")
        .delayUntil(_ -> delayer.apply(changes.stream()
            .filter(change -> change.newEvent() != null)
            .map(change -> correlationId + "-" + change.newEvent().type().id())
            .toList())
        )
        .flatMap(_ -> store(
                    timestamp,
                    correlationId,
                    changes.stream()
                        .filter(storing::isStored)
                        .toList()
                )
                .collectList()
                // The listener is told before the events are emitted to the one who triggered them, which fails if
                // that one has stopped listening, e.g. after the first event or a timeout
                // Not for a transaction whose only change is the deletion of the trigger which fired it
                .doOnNext(_ -> {
                  if (listener == null)
                    return;
                  var accepted = toListenerFormat(changes, storing);
                  if (!accepted.isEmpty())
                    listener.changeAccepted(correlationId, accepted);
                })
                .flatMap(x -> Mono.just("")
                    .contextWrite(ctx -> {
                          Map<UUID, Many<Event<?>>> responseSinks = responseSinks(ctx);
                          changes.stream()
                              .filter(change -> change.newEvent() != null)
                              .collect(Collectors.groupingBy(
                                  Change::entityId,
                                  toList()
                              ))
                              .forEach((entityId, collected) -> {
                                var changeList = inEmitOrder(collected);
                                Many<Event<?>> responseSink = responseSinks.get(entityId);
                                if (responseSink != null) {
                                  Debug.log("Found response sink for " + changeList.stream().map(c -> c.entityType().name() + "/" + c.entityId() + "/" + c.newEvent().typeName()).toList());
                                  changeList.forEach(change -> emit(responseSink, change.newEvent()));
                                }
                              });
                          return ctx;
                        }
                    ).thenReturn(x)
                )
                // Forward outgoing requests (for guaranteed delivery this will be the first attempt)
                .transformDeferredContextual((publisher, ctx) -> publisher
                    .doOnNext(_ -> {
                      Set<StoredEvent> stored = changes.stream()
                          .filter(change -> change.newEvent() != null && storing.isStored(change))
                          .map(change -> new StoredEvent(change.entityId(), change.newEvent().eventNumber()))
                          .collect(Collectors.toUnmodifiableSet());
                      actionTriggers(transitionStep).forEach(actionTrigger ->
                          // A processing of its own, with the caller's context, e.g. its correlation id and response
                          // sinks, so that the events of the outcome reach the callers, but without the deadline of the
                          // processing which triggered the action, as the outcome's processing gets one of its own,
                          // bounded by the deadline of a caller still waiting (see CALLER_DEADLINE), and with the
                          // action, which isn't pending for its own run and outcome. A failure, e.g. of the processing
                          // of the outcome once its retries are spent, is logged and told the listener, as no one waits for it.
                          triggerAction(actionTrigger, correlationId, transitionStep)
                              .contextWrite(Context.of(ctx).delete(RETRY_DEADLINE).put(OUTCOME_OF, new OutcomeOf(actionTrigger.action(), stored)))
                              .subscribe(_ -> {}, e -> actionFailed(correlationId, actionTrigger, e)));
                    })
                )
                .then()
        );
  }

  /// Logs that the action gave no outcome which was stored, and tells the listener, as no one waits for the failure
  private void actionFailed(String correlationId, ActionTrigger<?> actionTrigger, Throwable failure) {
    EntityType entityType = actionTrigger.eventLog().entityType();
    UUID entityId = actionTrigger.eventLog().entityId();
    String action = actionTrigger.action().name();
    Debug.log("ERROR: The action " + action + " on " + entityType.name() + " " + entityId + " gave no outcome which was stored", failure);
    if (listener != null)
      listener.actionFailed(correlationId, entityType, entityId, action, failure);
  }

  /// Emits the stored event to the caller of [#onEvent(Immediate, Object)] whose sink it is. An event which can't be
  /// emitted is logged and dropped, as it is stored already: failing would only keep the actions of its transition
  /// from being run. That is the case if the caller stopped listening, e.g. after its first event or a timeout, which
  /// an event stored later, by the outcome of an action, may find, or if another processing emits to the sink at the
  /// same time, e.g. the outcome of another action triggered by the caller's event.
  private static void emit(Many<Event<?>> responseSink, Event<?> event) {
    EmitResult result = responseSink.tryEmitNext(event);
    if (result.isFailure())
      Debug.log("Event " + event.typeName() + " not emitted to its caller (" + result + ")");
  }

  /// The response sinks of the calls of [#onEvent(Immediate, Object)] the processing is part of, by entity id
  private static Map<UUID, Many<Event<?>>> responseSinks(ContextView ctx) {
    return ctx.getOrDefault(RESPONSE_SINKS, Map.of());
  }

  /// The response sinks with the one of the entity, which replaces any it had, e.g. of an attempt which failed
  private static Map<UUID, Many<Event<?>>> withSink(Map<UUID, Many<Event<?>>> responseSinks, UUID entityId, Many<Event<?>> responseSink) {
    var sinks = new HashMap<>(responseSinks);
    sinks.put(entityId, responseSink);
    return Map.copyOf(sinks);
  }

  /// Runs the action and passes its outcome to its entity as the next event after the one which triggered the action,
  /// as the outcome is one of the action of that state. The outcome is that of [Action#failed] if the action gives
  /// none within its timeout (see [ActionTrigger#trigger]). Only the processing of the outcome is retried, never the
  /// action, which is run at most once. Another event stored on the entity first, e.g. the timeout of
  /// an outbox request, which is numbered as the next event too, wins the race, and the outcome is dropped: calculated
  /// from a newer event log it could be taken as the outcome of a later action, e.g. the response of a redispatched
  /// request. A transaction which failed as another one stored an event first on one of the other entities it
  /// triggers events on, also its id or index entity, which has the same entity id, is calculated again, which reads
  /// their event logs again.
  private <T> Mono<ProcessResult<?>> triggerAction(ActionTrigger<T> actionTrigger, String correlationId, TransitionStep<?> stage1) {
    EntityType entityType = actionTrigger.eventLog().entityType();
    UUID entityId = actionTrigger.eventLog().entityId();
    return actionTrigger.trigger(clock)
        .flatMap(triggerResult -> onEvent(
                correlationId,
                triggerResult,
                actionTrigger.eventLog(),
                stage1
            )
            .doOnError(e -> Debug.log("onEvent ERROR for " + triggerResult.eventType().name() + " on " + actionTrigger.eventLog().entityType().name() + ":" + entityId + ": " + e))
            .onErrorResume(
                e -> e instanceof EventAlreadyExists exists && exists.isOn(entityType, entityId),
                _ -> {
                  Debug.log("The outcome " + triggerResult.eventType().name() + " of the action " + actionTrigger.action().name() + " on " + entityId + " is dropped, as another event was stored on the entity first");
                  return Mono.empty();
                }
            )
            .retryWhen(retry())
            // An outcome the entity's state rejects is no outcome stored, which is told the listener as a failure, as
            // the entity waits for an event which doesn't come
            .flatMap(result -> result instanceof Rejected<?> rejected ? Mono.error(rejected.exception()) : Mono.just(result))
            // A deadline of its own, from when the outcome is processed, not that of the event which triggered the
            // action, whose context the outcome is processed in, but before the caller of that event gives up
            .contextWrite(ctx -> ctx.put(
                RETRY_DEADLINE,
                outcomeRetryDeadline(System.nanoTime(), ctx.getOrDefault(CALLER_DEADLINE, null))
            ))
        );
  }

  /// The entity types the state machine runs: those it was given, and those their transitions trigger events on
  public List<EntityType> entityTypes() {
    return resolved.entityTypes();
  }

  Traverser traverser(EntityType entityType) {
    return traversers.get(entityType);
  }

}
