package com.github.thxmasj.backend.http.inbox;

import static com.github.thxmasj.backend.core.Validated.invalid;
import static com.github.thxmasj.backend.core.Validated.valid;
import static com.github.thxmasj.backend.core.internal.EventTypes.eventTypesFor;

import com.github.thxmasj.backend.core.EntitySelector;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventType;
import com.github.thxmasj.backend.core.State;
import com.github.thxmasj.backend.core.TransitionModel;
import com.github.thxmasj.backend.core.TransitionModelBuilder.TransitionContext;
import com.github.thxmasj.backend.core.Validated;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import com.github.thxmasj.backend.http.Masking;
import com.github.thxmasj.backend.transport.inbox.Authorization;
import com.github.thxmasj.backend.transport.inbox.Checks;
import com.github.thxmasj.backend.transport.inbox.CustomReply;
import com.github.thxmasj.backend.transport.inbox.InboxProcess;
import com.github.thxmasj.backend.transport.inbox.InboxRequest;
import com.github.thxmasj.backend.transport.inbox.InboxRollback;
import com.github.thxmasj.backend.transport.inbox.InboxTransitions;
import com.github.thxmasj.backend.transport.inbox.RequestDefinition;
import com.github.thxmasj.backend.transport.inbox.Route;
import com.github.thxmasj.backend.transport.inbox.RoutedRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// An inbox request: an entity type whose entities are the requests of one type the application receives, with a
/// body of type `T`, which trigger an event on an entity of the application. `RequestRouting` routes a received request
/// to the first inbox request matching it, which validates it, dispatches it to the application and waits for the
/// application to respond by triggering a [ResponseEventType] on it (see [HttpInbox#Request]).
///
/// ```java
/// HttpInboxRequest<Order> PlaceOrder = HttpInboxRequest
///     .matching(Method.POST, "/orders")
///     .contentParser(HttpInbox.jsonParser(Order.class))
///     .authorizer(HttpInbox.bearerToken(verifier, "orders"))
///     .process(OrderPlaced, Orders, RoutedRequest::body, newEntity())
///     .build("PlaceOrder", UUID.fromString("..."));
/// ```
///
/// An inbox request matching its requests by a method and a path template, and parsing them with
/// [HttpInbox#jsonParser(Class)], can tell a client how to send them: see [#description()]. The path template names
/// the segments which vary, which [#pathEntityId(String)] and [#pathMessageId(String)] take the ids from:
///
/// ```java
/// HttpInboxRequest<Order> ChangeOrder = HttpInboxRequest
///     .matching(Method.PUT, "/orders/{orderId}/changes/{changeId}")
///     .contentParser(HttpInbox.jsonParser(Order.class))
///     .deduplicateOn(pathMessageId("changeId"))
///     .process(OrderChanged, Orders, RoutedRequest::body, pathEntityId("orderId"))
///     .build("ChangeOrder", UUID.fromString("..."));
/// ```
///
/// [#matching(Predicate)] takes requests a template can't express, which can't be described.
///
/// The event can depend on the content of the request: with several processes, each chosen by a predicate on the
/// parsed body ([#when(String, Predicate)]), the first one whose predicate matches is taken, and a request matching
/// none is answered with 400 Bad Request:
///
/// ```java
/// HttpInboxRequest<Enrolment> EnrolmentResult = HttpInboxRequest
///     .matching(Method.POST, "/enrolments")
///     .contentParser(HttpInbox.jsonParser(Enrolment.class))
///     .deduplicateOn((_, enrolment) -> valid(enrolment.messageId()))
///     .process(when("status == Accepted", e -> e.status() == ACCEPTED), Activate, Tokens, RoutedRequest::body, tokenOf())
///     .process(when("status == Rejected", e -> e.status() == REJECTED), Reject, Tokens, RoutedRequest::body, tokenOf())
///     .build("EnrolmentResult", UUID.fromString("..."));
/// ```
///
/// @param <T> the type of the body of the request
public sealed class HttpInboxRequest<T> implements InboxRequest permits HttpInboxRequest.NotStored {

  private final String name;
  private final UUID id;
  private final Predicate<HttpRequest<byte[]>> matcher;
  private final Rollback<?> rollback;
  private final Masking masking;
  private final RequestDefinition<HttpRequest<byte[]>, HttpResponse<byte[]>, Refused, T> definition;
  private final Map<State, List<TransitionModel<?, ?>>> transitions;
  private final RequestDescription description;

  private HttpInboxRequest(Steps<T, ?> builder, String name, UUID id) {
    this.name = Objects.requireNonNull(name);
    this.id = Objects.requireNonNull(id);
    this.matcher = builder.matcher;
    this.rollback = builder.rollback;
    this.masking = Masking.CREDENTIALS.and(builder.masking);
    this.description = describe(builder, name);
    String subject = "The request " + name;
    var deduplicateOn = resolveMessageId(subject, matcher, builder.deduplicateOn);
    List<Process<T, ?>> processes = builder.processes.stream()
        .<Process<T, ?>>map(p -> resolveEntityId(subject, matcher, p))
        .toList();
    if (deduplicateOn != null && masking.wholeResponseBody())
      throw new IllegalArgumentException("The request " + name + " masks the body of its response, so it can't be deduplicated, as a retry gets the response of the first request as stored");
    if (deduplicateOn != null && masking.masksMoreOfRequestsThan(Masking.CREDENTIALS))
      throw new IllegalArgumentException("The request " + name + " masks more of its requests than their credentials, so it can't be deduplicated, as a request differing from the first one in what is masked couldn't be told from a retry");
    var checks = new Checks<>(
        builder.contentParser,
        deduplicateOn,
        builder.authorizer,
        processes.stream().map(p -> new Route<HttpRequest<byte[]>, T>(p.content() == null ? null : p.content().predicate(), p.selector())).toList()
    );
    this.definition = new RequestDefinition<>(
        this,
        matcher,
        checks,
        processes.stream().<InboxProcess<HttpRequest<byte[]>, T, ?>>map(HttpInboxRequest::inboxProcess).toList(),
        builder.normalizer::apply,
        builder.responses.stream().<CustomReply<?, HttpResponse<byte[]>>>map(HttpInboxRequest::customReply).toList(),
        rollback != null ? inboxRollback(rollback) : null,
        masking::mask,
        masking::mask,
        masking::appliesTo
    );
    this.transitions = InboxTransitions.of(definition, HttpInboxEventTypes.TRANSPORT);
  }

  private static <T, U> InboxProcess<HttpRequest<byte[]>, T, U> inboxProcess(Process<T, U> process) {
    return new InboxProcess<>(
        process.content() != null ? process.content().description() : null,
        process.eventType(),
        process.entityType(),
        process.input()
    );
  }

  private static <I> CustomReply<I, HttpResponse<byte[]>> customReply(Response<I> response) {
    return new CustomReply<>(response.eventType(), response.messageCreator());
  }

  private static <R> InboxRollback<HttpRequest<byte[]>, Refused> inboxRollback(Rollback<R> rollback) {
    return new InboxRollback<>(rollback.matcher(), rollback.checks(), rollback.normalizer()::apply);
  }

  private static RequestDescription describe(Steps<?, ?> builder, String name) {
    if (!(builder.matcher instanceof PathMatcher(Method method, PathTemplate path)))
      return null;
    Optional<RequestDescription.Rollback> rollback = Optional.empty();
    if (builder.rollback != null) {
      if (builder.rollback.description == null)
        return null;
      rollback = Optional.of(builder.rollback.description);
    }
    return new RequestDescription(
        name,
        new RequestDescription.Endpoint(method, path.toString(), path.parameters()),
        describeContent(builder.contentParser),
        Optional.ofNullable(builder.deduplicateOn).map(HttpInboxRequest::describeMessageId),
        describeAuthorization(builder.authorizer),
        builder.processes.stream()
            .map(p -> new RequestDescription.Process(
                Optional.ofNullable(p.content()).map(Content::description),
                p.eventType(),
                p.entityType(),
                switch (p.selector()) {
                  case NewEntity<?> _ -> new RequestDescription.Entity.New();
                  case PathEntityId<?>(String parameter) -> new RequestDescription.Entity.Existing(new RequestDescription.Value.PathParameter(parameter));
                  default -> new RequestDescription.Entity.Undescribed();
                }
            ))
            .toList(),
        rollback
    );
  }

  private static RequestDescription.Content describeContent(Function<HttpRequest<byte[]>, ?> contentParser) {
    return switch (contentParser) {
      case NoContent _ -> new RequestDescription.Content.None();
      case JsonParser<?> parser -> new RequestDescription.Content.Json(parser.contentType(), parser.validates());
      default -> new RequestDescription.Content.Undescribed();
    };
  }

  private static RequestDescription.Authorization describeAuthorization(BiFunction<HttpRequest<byte[]>, ?, Authorization<Refused>> authorizer) {
    return switch (authorizer) {
      case null -> new RequestDescription.Authorization.None();
      case AccessTokenAuthorizer<?> accessToken -> new RequestDescription.Authorization.AccessToken(accessToken.requiredScopes(), accessToken.schemes());
      default -> new RequestDescription.Authorization.Undescribed();
    };
  }

  private static RequestDescription.Value describeMessageId(BiFunction<HttpRequest<byte[]>, ?, Validated<String>> deduplicateOn) {
    return deduplicateOn instanceof PathMessageId<?>(String parameter)
        ? new RequestDescription.Value.PathParameter(parameter)
        : new RequestDescription.Value.Undescribed();
  }

  /// The message id as `deduplicateOn` gives it, with one of [#pathMessageId(String)] taken from the path of the
  /// matcher
  private static <T> BiFunction<HttpRequest<byte[]>, T, Validated<String>> resolveMessageId(
      String subject,
      Predicate<HttpRequest<byte[]>> matcher,
      BiFunction<HttpRequest<byte[]>, T, Validated<String>> deduplicateOn
  ) {
    if (!(deduplicateOn instanceof PathMessageId<?>(String parameter)))
      return deduplicateOn;
    var pathMatcher = pathMatcher(subject, "message id", parameter, matcher);
    return (request, _) -> {
      String value = pathMatcher.parameter(request, parameter);
      return value == null ? invalid("Unable to extract message id from path") : valid(value);
    };
  }

  /// The process with a selector of [#pathEntityId(String)] taking the id from the path of the matcher
  private static <T, U> Process<T, U> resolveEntityId(String subject, Predicate<HttpRequest<byte[]>> matcher, Process<T, U> process) {
    if (!(process.selector() instanceof PathEntityId<?>(String parameter)))
      return process;
    var pathMatcher = pathMatcher(subject, "entity id", parameter, matcher);
    return new Process<>(
        process.content(),
        process.eventType(),
        process.entityType(),
        process.input(),
        (request, _) -> entityId(pathMatcher.parameter(request, parameter))
    );
  }

  private static PathMatcher pathMatcher(String subject, String value, String parameter, Predicate<HttpRequest<byte[]>> matcher) {
    if (matcher instanceof PathMatcher pathMatcher && pathMatcher.path().hasParameter(parameter))
      return pathMatcher;
    throw new IllegalArgumentException(subject + " takes its " + value + " from the path parameter " + parameter + ", which "
        + (matcher instanceof PathMatcher(_, PathTemplate path)
            ? "its path template " + path + " doesn't have"
            : "it can't, as it matches requests by a predicate rather than a path template"));
  }

  /// Starts building an inbox request taking the requests the matcher matches, e.g. by their method and path. Such a
  /// request has no [#description()]: [#matching(Method, String)] matches requests in a way which can be described.
  public static ContentStep matching(Predicate<HttpRequest<byte[]>> matcher) {
    return new ContentStep(Objects.requireNonNull(matcher));
  }

  /// Starts building an inbox request taking the requests with the method and a path matching the template, e.g.
  /// `/orders/{orderId}`: each segment is either literal or a parameter, `{name}`, which matches any non-empty
  /// segment, and which [#pathEntityId(String)] and [#pathMessageId(String)] can take an id from. The query string of
  /// a request is ignored.
  ///
  /// @throws IllegalArgumentException if the template doesn't start with `/`, has a segment with a brace which isn't
  ///                                  a whole parameter, or has two parameters with the same name
  public static ContentStep matching(Method method, String pathTemplate) {
    return new ContentStep(new PathMatcher(Objects.requireNonNull(method), PathTemplate.parse(pathTemplate)));
  }

  /// What a client needs to know to send the requests: their method and path, their content and where their ids are.
  /// It is empty if the requests, or the rollbacks, are matched by a predicate ([#matching(Predicate)]) rather than by
  /// a method and a path template ([#matching(Method, String)]).
  public Optional<RequestDescription> description() {
    return Optional.ofNullable(description);
  }

  /// Matches requests by their method and path
  private record PathMatcher(Method method, PathTemplate path) implements Predicate<HttpRequest<byte[]>> {

    @Override
    public boolean test(HttpRequest<byte[]> request) {
      return request.method() == method && path.match(request.uri()) != null;
    }

    /// The value of the parameter in the path of the request, or null if the path doesn't match
    String parameter(HttpRequest<byte[]> request, String name) {
      Map<String, String> values = path.match(request.uri());
      return values == null ? null : values.get(name);
    }

  }

  /// The content parser of `noContent()`
  private record NoContent() implements Function<HttpRequest<byte[]>, Validated<Void>> {

    @Override
    public Validated<Void> apply(HttpRequest<byte[]> request) {
      return valid(null);
    }

  }

  /// The selector of [#newEntity()]
  private record NewEntity<T>() implements BiFunction<HttpRequest<byte[]>, T, Validated<EntitySelector>> {

    @Override
    public Validated<EntitySelector> apply(HttpRequest<byte[]> request, T content) {
      return valid(EntitySelector.newEntity());
    }

  }

  /// The selector of [#pathEntityId(String)], which the inbox request replaces by one reading its path
  private record PathEntityId<T>(String parameter) implements BiFunction<HttpRequest<byte[]>, T, Validated<EntitySelector>> {

    @Override
    public Validated<EntitySelector> apply(HttpRequest<byte[]> request, T content) {
      throw new IllegalStateException("The path parameter " + parameter + " is only read by an inbox request");
    }

  }

  /// The message id of [#pathMessageId(String)], which the inbox request replaces by one reading its path
  private record PathMessageId<T>(String parameter) implements BiFunction<HttpRequest<byte[]>, T, Validated<String>> {

    @Override
    public Validated<String> apply(HttpRequest<byte[]> request, T content) {
      throw new IllegalStateException("The path parameter " + parameter + " is only read by an inbox request");
    }

  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public UUID id() {
    return id;
  }

  @Override
  public String toString() {
    return name;
  }

  /// An inbox request whose requests are not stored, built with [Builder#notStored()]. A request which is not stored
  /// is an entity of the session only, as every `RequestRouting` entity is (see [EntityType.NotStored]), while the
  /// events its process triggers on the application are stored if they are of stored types.
  public static final class NotStored<T> extends HttpInboxRequest<T> implements EntityType.NotStored {

    private NotStored(Steps<T, ?> builder, String name, UUID id) {
      super(builder, name, id);
    }
  }

  /// What of the requests and responses is masked in the event log, [Masking#CREDENTIALS] and what
  /// [Steps#masking(Masking)] adds
  public Masking masking() {
    return masking;
  }

  public Map<State, List<TransitionModel<?, ?>>> transitions() {
    return transitions;
  }

  public List<EventType<?, ?>> eventTypes() {
    return transitions.values().stream()
        .flatMap(List::stream)
        .flatMap(t -> eventTypesFor(t).stream())
        .distinct()
        .toList();
  }

  /// Whether the request is one of this inbox request
  public boolean matches(HttpRequest<byte[]> request) {
    return matcher.test(request);
  }

  /// Whether the request is a rollback of a request of this inbox request
  public boolean matchesRollback(HttpRequest<byte[]> request) {
    return rollback != null && rollback.matcher().test(request);
  }

  RequestDefinition<HttpRequest<byte[]>, HttpResponse<byte[]>, Refused, T> definition() {return definition;}

  /// The method and path of the requests, or empty if they are matched by a predicate. It is given also if the request
  /// has no [#description()], as its rollback is matched by a predicate.
  Optional<RequestDescription.Endpoint> endpoint() {
    return endpoint(matcher);
  }

  /// The method and path of the rollbacks, or empty if there are none or they are matched by a predicate
  Optional<RequestDescription.Endpoint> rollbackEndpoint() {
    return rollback == null ? Optional.empty() : endpoint(rollback.matcher());
  }

  private static Optional<RequestDescription.Endpoint> endpoint(Predicate<HttpRequest<byte[]>> matcher) {
    return matcher instanceof PathMatcher(Method method, PathTemplate path)
        ? Optional.of(new RequestDescription.Endpoint(method, path.toString(), path.parameters()))
        : Optional.empty();
  }

  /// A predicate on the parsed body of a request, choosing the process of the request
  ///
  /// @param description describes the predicate in the diagram of the inbox request, e.g. `status == Accepted`
  public record Content<T>(String description, Predicate<T> predicate) {

    public Content {
      Objects.requireNonNull(description);
      Objects.requireNonNull(predicate);
    }

  }

  /// A predicate on the parsed body of a request, choosing the process of the request
  ///
  /// @param description describes the predicate in the diagram of the inbox request, e.g. `status == Accepted`
  public static <T> Content<T> when(String description, Predicate<T> predicate) {
    return new Content<>(description, predicate);
  }

  /// The event triggered on the application for a request
  ///
  /// @param content chooses the process by the body of the request, or null for any body
  /// @param eventType the event type triggered
  /// @param entityType the entity type of the entity the event is triggered on
  /// @param input creates the data of the event from the request
  /// @param selector selects the entity the event is triggered on
  record Process<T, U>(
      Content<T> content,
      EventType<U, ?> eventType,
      EntityType entityType,
      Function<RoutedRequest<HttpRequest<byte[]>, T>, U> input,
      BiFunction<HttpRequest<byte[]>, T, ? extends Validated<? extends EntitySelector>> selector
  ) {}

  /// A response the application gives by triggering the event type on the request, created from the event's data
  record Response<I>(ResponseEventType<I> eventType, Function<TransitionContext<I>, HttpResponse<byte[]>> messageCreator) {}

  /// Requests rolling back a request of an inbox request, given to [DeduplicatedBuilder#rollback(Rollback.Builder)].
  /// A rollback is built like the inbox request, with content of a type of its own, and its `deduplicateOn` gives the
  /// message id of the request it rolls back, the same one the `deduplicateOn` of the request gives. The message id may
  /// be in the path:
  ///
  /// ```java
  /// .rollback(Rollback
  ///     .matching(Method.DELETE, "/orders/{orderId}")
  ///     .noContent()
  ///     .deduplicateOn(pathMessageId("orderId"))
  ///     .authorizer(HttpInbox.bearerToken(verifier, "orders")))
  /// ```
  ///
  /// or in the content:
  ///
  /// ```java
  /// .rollback(Rollback
  ///     .matching(Method.POST, "/order-reversals")
  ///     .contentParser(HttpInbox.jsonParser(OrderReversal.class))
  ///     .deduplicateOn((_, reversal) -> valid(reversal.orderId()))
  ///     .authorizer(HttpInbox.bearerToken(verifier, "orders")))
  /// ```
  ///
  /// @param <R> the type of the content of a rollback
  public static final class Rollback<R> {

    private final Predicate<HttpRequest<byte[]>> matcher;
    private final Function<HttpRequest<byte[]>, Validated<R>> contentParser;
    private final BiFunction<HttpRequest<byte[]>, R, Validated<String>> deduplicateOn;
    private final BiFunction<HttpRequest<byte[]>, R, Authorization<Refused>> authorizer;
    private final Function<HttpRequest<byte[]>, HttpRequest<byte[]>> normalizer;
    private final RequestDescription.Rollback description;

    private Rollback(Builder<R> builder) {
      this.matcher = builder.matcher;
      this.contentParser = builder.contentParser;
      this.deduplicateOn = resolveMessageId("The rollback", builder.matcher, builder.deduplicateOn);
      this.authorizer = builder.authorizer;
      this.normalizer = builder.normalizer;
      this.description = builder.matcher instanceof PathMatcher(Method method, PathTemplate path)
          ? new RequestDescription.Rollback(
              new RequestDescription.Endpoint(method, path.toString(), path.parameters()),
              describeContent(builder.contentParser),
              describeMessageId(builder.deduplicateOn),
              describeAuthorization(builder.authorizer)
          )
          : null;
    }

    /// Starts building a rollback taking the requests the matcher matches, e.g. by their method and path. The request
    /// it rolls back then has no [HttpInboxRequest#description()].
    public static ContentStep matching(Predicate<HttpRequest<byte[]>> matcher) {
      return new ContentStep(Objects.requireNonNull(matcher));
    }

    /// Starts building a rollback taking the requests with the method and a path matching the template, as
    /// [HttpInboxRequest#matching(Method, String)] does
    ///
    /// @throws IllegalArgumentException if the template is invalid, see [HttpInboxRequest#matching(Method, String)]
    public static ContentStep matching(Method method, String pathTemplate) {
      return new ContentStep(new PathMatcher(Objects.requireNonNull(method), PathTemplate.parse(pathTemplate)));
    }

    Predicate<HttpRequest<byte[]>> matcher() {return matcher;}

    Checks<HttpRequest<byte[]>, R, Refused> checks() {return new Checks<>(contentParser, deduplicateOn, authorizer, null);}

    Function<HttpRequest<byte[]>, HttpRequest<byte[]>> normalizer() {return normalizer;}

    /// The step introducing the type of the content of a rollback
    public static final class ContentStep {

      private final Predicate<HttpRequest<byte[]>> matcher;

      private ContentStep(Predicate<HttpRequest<byte[]>> matcher) {
        this.matcher = matcher;
      }

      /// The content of a rollback is parsed by the parser, and the rollback is answered with 400 Bad Request if it is
      /// invalid
      public <R> DeduplicationStep<R> contentParser(Function<HttpRequest<byte[]>, Validated<R>> contentParser) {
        return new DeduplicationStep<>(matcher, Objects.requireNonNull(contentParser));
      }

      /// The content of a rollback is ignored
      public DeduplicationStep<Void> noContent() {
        return new DeduplicationStep<>(matcher, new NoContent());
      }

    }

    /// The step introducing the message id of the request a rollback rolls back, which every rollback needs
    public static final class DeduplicationStep<R> {

      private final Predicate<HttpRequest<byte[]>> matcher;
      private final Function<HttpRequest<byte[]>, Validated<R>> contentParser;

      private DeduplicationStep(Predicate<HttpRequest<byte[]>> matcher, Function<HttpRequest<byte[]>, Validated<R>> contentParser) {
        this.matcher = matcher;
        this.contentParser = contentParser;
      }

      /// The message id of the request a rollback rolls back, e.g. from its path or its content, the same one the
      /// request's `deduplicateOn` gives. Rollbacks with the same message id are deduplicated like requests: see
      /// [Builder#normalizer(Function)]. A rollback with an invalid message id is answered with 400 Bad Request.
      public Builder<R> deduplicateOn(BiFunction<HttpRequest<byte[]>, R, Validated<String>> deduplicateOn) {
        return new Builder<>(matcher, contentParser, Objects.requireNonNull(deduplicateOn));
      }

    }

    /// Builds a rollback. The authorizer is required if the request has one and not allowed otherwise.
    public static final class Builder<R> {

      private final Predicate<HttpRequest<byte[]>> matcher;
      private final Function<HttpRequest<byte[]>, Validated<R>> contentParser;
      private final BiFunction<HttpRequest<byte[]>, R, Validated<String>> deduplicateOn;
      private BiFunction<HttpRequest<byte[]>, R, Authorization<Refused>> authorizer;
      private Function<HttpRequest<byte[]>, HttpRequest<byte[]>> normalizer = Function.identity();

      private Builder(
          Predicate<HttpRequest<byte[]>> matcher,
          Function<HttpRequest<byte[]>, Validated<R>> contentParser,
          BiFunction<HttpRequest<byte[]>, R, Validated<String>> deduplicateOn
      ) {
        this.matcher = matcher;
        this.contentParser = contentParser;
        this.deduplicateOn = deduplicateOn;
      }

      /// Authorizes a rollback, which rolls back the request with the message id the same subject sent. The rollback
      /// has an authorizer of its own, as its content is not the request's. A request with an authorizer needs a
      /// rollback with one, and a request without one a rollback without one.
      public Builder<R> authorizer(BiFunction<HttpRequest<byte[]>, R, Authorization<Refused>> authorizer) {
        this.authorizer = Objects.requireNonNull(authorizer);
        return this;
      }

      /// Normalizes a rollback before it is compared with the first rollback of the request. A rollback equal to the
      /// first one after normalizing is a retry and gets its response, and another is a second rollback, which is
      /// rejected with 400 Bad Request. Without a normalizer, rollbacks are compared as they are, headers and content
      /// included, so a retry must be sent as it was. A normalizer which removes e.g. the date and tracing headers lets
      /// a retry differ in them, and one which keeps e.g. `X-Correlation-Id` tells a second rollback by it.
      public Builder<R> normalizer(Function<HttpRequest<byte[]>, HttpRequest<byte[]>> normalizer) {
        this.normalizer = Objects.requireNonNull(normalizer);
        return this;
      }

    }

  }

  /// The step introducing the type of the body of the request
  public static final class ContentStep {

    private final Predicate<HttpRequest<byte[]>> matcher;

    private ContentStep(Predicate<HttpRequest<byte[]>> matcher) {
      this.matcher = matcher;
    }

    /// The body of a request is parsed by the parser, and the request is answered with 400 Bad Request if it is invalid
    public <T> Builder<T> contentParser(Function<HttpRequest<byte[]>, Validated<T>> contentParser) {
      return new Builder<>(matcher, Objects.requireNonNull(contentParser));
    }

    /// The body of a request is ignored
    public Builder<Void> noContent() {
      return new Builder<>(matcher, new NoContent());
    }

  }

  /// The steps of every builder of an inbox request, each of which returns the builder. A process is required, the rest
  /// is optional. [Builder] starts building one, [DeduplicatedBuilder] builds one with `deduplicateOn`, which can be
  /// rolled back, and [NotStoredBuilder] one whose requests are not stored, which can't be deduplicated.
  ///
  /// The builders are staged, as fluent builders commonly are: a request is declared in one chain of calls, and what
  /// each call returns is what the chain goes on with. `deduplicateOn` and `notStored()` return a builder of another
  /// type, so that a request which is both deduplicated and not stored doesn't compile, and its type tells whether it
  /// is stored. A builder kept in a variable and called step by step, dropping what a step returns, is a misuse rather
  /// than a style which is supported: the other steps happen to return the builder they are called on, but these two
  /// don't.
  ///
  /// @param <B> the type of the builder, which every step returns
  public abstract static sealed class Steps<T, B extends Steps<T, B>>
      permits Builder, DeduplicatedBuilder, NotStoredBuilder {

    private final Predicate<HttpRequest<byte[]>> matcher;
    private final Function<HttpRequest<byte[]>, Validated<T>> contentParser;
    private BiFunction<HttpRequest<byte[]>, T, Validated<String>> deduplicateOn;
    private BiFunction<HttpRequest<byte[]>, T, Authorization<Refused>> authorizer;
    private final List<Process<T, ?>> processes = new ArrayList<>();
    private Function<HttpRequest<byte[]>, HttpRequest<byte[]>> normalizer = Function.identity();
    private final List<Response<?>> responses = new ArrayList<>();
    private Rollback<?> rollback;
    private Masking masking = Masking.NONE;

    private Steps(Predicate<HttpRequest<byte[]>> matcher, Function<HttpRequest<byte[]>, Validated<T>> contentParser) {
      this.matcher = matcher;
      this.contentParser = contentParser;
    }

    private Steps(Steps<T, ?> other) {
      this.matcher = other.matcher;
      this.contentParser = other.contentParser;
      this.deduplicateOn = other.deduplicateOn;
      this.authorizer = other.authorizer;
      this.processes.addAll(other.processes);
      this.normalizer = other.normalizer;
      this.responses.addAll(other.responses);
      this.rollback = other.rollback;
      this.masking = other.masking;
    }

    @SuppressWarnings("unchecked")
    private B self() {
      return (B) this;
    }

    /// Authorizes a request, e.g. with [HttpInbox#bearerToken(AccessTokenVerifier, String...)]. A refused request is
    /// answered as its [Refused] says, with the status code, challenge and reason.
    public B authorizer(BiFunction<HttpRequest<byte[]>, T, Authorization<Refused>> authorizer) {
      this.authorizer = authorizer;
      return self();
    }

    /// The event a request triggers on the application, whatever its content. With processes chosen by the content
    /// before it, it is taken when none of them matches.
    ///
    /// @param eventType the event type triggered
    /// @param entityType the entity type of the entity the event is triggered on
    /// @param input creates the data of the event from the request
    /// @param selector selects the entity the event is triggered on, e.g. [#newEntity()] or [#parseEntityId(String,
    ///                 int)]
    public <U> B process(
        EventType<U, ?> eventType,
        EntityType entityType,
        Function<RoutedRequest<HttpRequest<byte[]>, T>, U> input,
        BiFunction<HttpRequest<byte[]>, T, ? extends Validated<? extends EntitySelector>> selector
    ) {
      return addProcess(null, eventType, entityType, input, selector);
    }

    /// The event a request with the content triggers on the application. The processes are tried in the order they
    /// are given, the first one whose content matches is taken, and a request matching none is answered with 400 Bad
    /// Request. `deduplicateOn`, the authorizer and the normalizer are the same for all of them.
    ///
    /// @param content the predicate on the parsed body choosing the process, see [HttpInboxRequest#when(String,
    ///                Predicate)]
    /// @param eventType the event type triggered
    /// @param entityType the entity type of the entity the event is triggered on
    /// @param input creates the data of the event from the request
    /// @param selector selects the entity the event is triggered on, e.g. [#newEntity()] or [#parseEntityId(String,
    ///                 int)]
    public <U> B process(
        Content<T> content,
        EventType<U, ?> eventType,
        EntityType entityType,
        Function<RoutedRequest<HttpRequest<byte[]>, T>, U> input,
        BiFunction<HttpRequest<byte[]>, T, ? extends Validated<? extends EntitySelector>> selector
    ) {
      return addProcess(Objects.requireNonNull(content), eventType, entityType, input, selector);
    }

    /// The event, without data, a request triggers on the application, whatever its content. See
    /// [#process(EventType, EntityType, Function, BiFunction)].
    ///
    /// @param eventType the event type triggered
    /// @param entityType the entity type of the entity the event is triggered on
    /// @param selector selects the entity the event is triggered on, e.g. [#newEntity()] or [#parseEntityId(String,
    ///                 int)]
    public B process(
        EventType<Void, ?> eventType,
        EntityType entityType,
        BiFunction<HttpRequest<byte[]>, T, ? extends Validated<? extends EntitySelector>> selector
    ) {
      return addProcess(null, eventType, entityType, _ -> null, selector);
    }

    /// The event, without data, a request with the content triggers on the application. See
    /// [#process(Content, EventType, EntityType, Function, BiFunction)].
    ///
    /// @param content the predicate on the parsed body choosing the process, see [HttpInboxRequest#when(String,
    ///                Predicate)]
    /// @param eventType the event type triggered
    /// @param entityType the entity type of the entity the event is triggered on
    /// @param selector selects the entity the event is triggered on, e.g. [#newEntity()] or [#parseEntityId(String,
    ///                 int)]
    public B process(
        Content<T> content,
        EventType<Void, ?> eventType,
        EntityType entityType,
        BiFunction<HttpRequest<byte[]>, T, ? extends Validated<? extends EntitySelector>> selector
    ) {
      return addProcess(Objects.requireNonNull(content), eventType, entityType, _ -> null, selector);
    }

    private <U> B addProcess(
        Content<T> content,
        EventType<U, ?> eventType,
        EntityType entityType,
        Function<RoutedRequest<HttpRequest<byte[]>, T>, U> input,
        BiFunction<HttpRequest<byte[]>, T, ? extends Validated<? extends EntitySelector>> selector
    ) {
      processes.add(new Process<>(
          content,
          Objects.requireNonNull(eventType),
          Objects.requireNonNull(entityType),
          Objects.requireNonNull(input),
          Objects.requireNonNull(selector)
      ));
      return self();
    }

    /// A response of the application other than those of [HttpInbox#RequestCompleted] and the like, created by the
    /// message creator from the data of the event the application triggers on the request
    public <I> B response(
        ResponseEventType<I> eventType,
        Function<TransitionContext<I>, HttpResponse<byte[]>> messageCreator
    ) {
      responses.add(new Response<>(Objects.requireNonNull(eventType), Objects.requireNonNull(messageCreator)));
      return self();
    }

    /// Normalizes a request before it is compared with the first request with the same message id, so that a retried
    /// request is recognised as one even if it differs in e.g. headers
    public B normalizer(Function<HttpRequest<byte[]>, HttpRequest<byte[]>> normalizer) {
      this.normalizer = Objects.requireNonNull(normalizer);
      return self();
    }

    /// Masks what the masking gives of the requests and responses in the event log, besides
    /// [Masking#CREDENTIALS], which every inbox request masks. The transitions see the whole request and response.
    ///
    /// A retried request is compared with the first one as stored, so the two are masked before they are compared: a
    /// retry may differ from the first request in its credentials, e.g. a refreshed access token. A request which
    /// masks more of its requests than [Masking#CREDENTIALS] can't be deduplicated, as a request differing from the
    /// first one in what is masked couldn't be told from a retry. A retry gets the response of the first one as
    /// stored, so a request which masks the body of its response can't be deduplicated either, and a retry whose
    /// first response has a masked header, e.g. a `Set-Cookie`, is answered with 409 Conflict, as it can't be
    /// repeated.
    public B masking(Masking masking) {
      this.masking = this.masking.and(Objects.requireNonNull(masking));
      return self();
    }

  }

  /// Starts building an inbox request, see [Steps]. An inbox request which can be rolled back needs `deduplicateOn`
  /// first, which gives a [DeduplicatedBuilder], and one which is not stored `notStored()`, which gives a
  /// [NotStoredBuilder].
  public static final class Builder<T> extends Steps<T, Builder<T>> {

    private Builder(Predicate<HttpRequest<byte[]>> matcher, Function<HttpRequest<byte[]>, Validated<T>> contentParser) {
      super(matcher, contentParser);
    }

    /// The message id of a request, e.g. from its path, by which a retried request is recognised and gets the response
    /// of the first one, and by which a request is rolled back. Without it, requests are not deduplicated: each one is
    /// dispatched to the application, and the request can't be rolled back.
    ///
    /// The message id is the authorized subject's, so with an [#authorizer(BiFunction)] two clients never share one. A
    /// retry is compared with the first request without their credentials, which are masked, so without an authorizer
    /// another client sending a request with the message id and the body of an earlier one gets its response.
    public DeduplicatedBuilder<T> deduplicateOn(BiFunction<HttpRequest<byte[]>, T, Validated<String>> deduplicateOn) {
      return new DeduplicatedBuilder<>(this, Objects.requireNonNull(deduplicateOn));
    }

    /// The requests are not stored, e.g. requests for static files, health checks or pages rendered from other
    /// entities, or a request with credentials which its process turns into events of its own. The events the process
    /// triggers on the application are stored if they are of stored types. A request which is not stored can't be
    /// deduplicated, so it has no `deduplicateOn`, and the application must respond in the session of the request,
    /// e.g. by the callback of an outbox request, but not by a delayed or conditional trigger, which fires in a session
    /// of its own, as only the session finds the request.
    ///
    /// It is a stage of the builder (see [Steps]): it gives a builder of another type, which the request is built with,
    /// and leaves the builder it is called on as it was, so dropping what it returns builds a request which is stored.
    public NotStoredBuilder<T> notStored() {
      return new NotStoredBuilder<>(this);
    }

    public HttpInboxRequest<T> build(String name, UUID id) {
      return new HttpInboxRequest<>(this, name, id);
    }

  }

  /// Builds an inbox request whose requests are not stored, see [Builder#notStored()], which can't be deduplicated nor
  /// rolled back, as a retry or a rollback is recognised by the request stored
  public static final class NotStoredBuilder<T> extends Steps<T, NotStoredBuilder<T>> {

    private NotStoredBuilder(Builder<T> builder) {
      super(builder);
    }

    public NotStored<T> build(String name, UUID id) {
      return new NotStored<>(this, name, id);
    }

  }

  /// Builds an inbox request with `deduplicateOn`, which can be rolled back by its message id
  public static final class DeduplicatedBuilder<T> extends Steps<T, DeduplicatedBuilder<T>> {

    private DeduplicatedBuilder(Builder<T> builder, BiFunction<HttpRequest<byte[]>, T, Validated<String>> deduplicateOn) {
      super(builder);
      ((Steps<T, ?>) this).deduplicateOn = deduplicateOn;
    }

    /// The message id of a request, see [Builder#deduplicateOn(BiFunction)]
    public DeduplicatedBuilder<T> deduplicateOn(BiFunction<HttpRequest<byte[]>, T, Validated<String>> deduplicateOn) {
      ((Steps<T, ?>) this).deduplicateOn = Objects.requireNonNull(deduplicateOn);
      return this;
    }

    /// Requests the rollback matches roll back the request with the message id its `deduplicateOn` gives, by rolling
    /// back the events the request caused on the application. A rollback of a request not received yet makes a later
    /// request with the message id rejected. The processes of a request which can be rolled back must have the same
    /// entity type. See [Rollback].
    public DeduplicatedBuilder<T> rollback(Rollback.Builder<?> rollback) {
      ((Steps<T, ?>) this).rollback = new Rollback<>(Objects.requireNonNull(rollback));
      return this;
    }

    public HttpInboxRequest<T> build(String name, UUID id) {
      return new HttpInboxRequest<>(this, name, id);
    }

  }

  /// The existing entity with the id. An entity can't be created with an id from a request, as it would not be
  /// time-ordered.
  public static Validated<EntitySelector> entityId(String s) {
    if (s == null)
      return invalid("Entity id is missing");
    UUID uuid;
    try {
      uuid = UUID.fromString(s);
    } catch (IllegalArgumentException e) {
      return invalid("Entity id is invalid: " + e.getMessage());
    }
    return valid(EntitySelector.entityId(uuid));
  }

  /// The existing entity with the id
  public static Validated<EntitySelector> entityId(UUID uuid) {
    if (uuid == null)
      return invalid("Entity id is missing");
    return valid(EntitySelector.entityId(uuid));
  }

  /// A new entity for every request
  public static <T> BiFunction<HttpRequest<byte[]>, T, Validated<EntitySelector>> newEntity() {
    return new NewEntity<>();
  }

  /// The existing entity with the id in the parameter of the path, e.g. `orderId` of `/orders/{orderId}`. The inbox
  /// request must be matched by a path template with the parameter, see [#matching(Method, String)], and the building
  /// of it fails otherwise. An entity can't be created with an id from a request, as it would not be time-ordered.
  public static <T> BiFunction<HttpRequest<byte[]>, T, Validated<EntitySelector>> pathEntityId(String parameter) {
    return new PathEntityId<>(Objects.requireNonNull(parameter));
  }

  /// The message id in the parameter of the path, e.g. `orderId` of `/orders/{orderId}`. The inbox request or rollback
  /// must be matched by a path template with the parameter, see [#matching(Method, String)], and the building of it
  /// fails otherwise.
  public static <T> BiFunction<HttpRequest<byte[]>, T, Validated<String>> pathMessageId(String parameter) {
    return new PathMessageId<>(Objects.requireNonNull(parameter));
  }

  /// The existing entity with the id in the request line. An entity can't be created with an id from a request, as
  /// it would not be time-ordered.
  public static <T> BiFunction<HttpRequest<byte[]>, T, Validated<EntitySelector>> parseEntityId(
      String requestLinePattern,
      int captureGroup
  ) {
    return parseEntityId(Pattern.compile(requestLinePattern), captureGroup);
  }

  /// The existing entity with the id in the request line. An entity can't be created with an id from a request, as
  /// it would not be time-ordered.
  public static <T> BiFunction<HttpRequest<byte[]>, T, Validated<EntitySelector>> parseEntityId(
      Pattern requestLinePattern,
      int captureGroup
  ) {
    return (request, _) -> {
      Matcher matcher = requestLinePattern.matcher(request.requestLine());
      String s = matcher.find() ? matcher.group(captureGroup) : null;
      if (s == null)
        return invalid("Unable to extract entity id from request line");
      try {
        return valid(EntitySelector.entityId(UUID.fromString(s)));
      } catch (IllegalArgumentException e) {
        return invalid("Entity id is not a valid UUID");
      }
    };
  }

  /// The message id in the request line
  public static <T> BiFunction<HttpRequest<byte[]>, T, Validated<String>> parseMessageId(
      String requestLinePattern,
      int captureGroup
  ) {
    return parseMessageId(Pattern.compile(requestLinePattern), captureGroup);
  }

  /// The message id in the request line
  public static <T> BiFunction<HttpRequest<byte[]>, T, Validated<String>> parseMessageId(
      Pattern requestLinePattern,
      int captureGroup
  ) {
    return (request, _) -> {
      Matcher matcher = requestLinePattern.matcher(request.requestLine());
      String s = matcher.find() ? matcher.group(captureGroup) : null;
      if (s == null)
        return invalid("Unable to extract message id from request line");
      return valid(s);
    };
  }

}
