package com.github.thxmasj.backend.docdiagrams;

import static com.github.thxmasj.backend.transport.inbox.InboxMessageIds.MessageIds;
import static com.github.thxmasj.backend.docdiagrams.ExampleLogs.at;
import static com.github.thxmasj.backend.docdiagrams.ExampleLogs.log;
import static com.github.thxmasj.backend.templates.cardpayment.Identifiers.Ids;

import com.github.thxmasj.backend.backoffice.Backoffice;
import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.EventLog;
import com.github.thxmasj.backend.diagram.EntityRelationshipDiagramFormatter;
import com.github.thxmasj.backend.diagram.GraphvizFormatter;
import com.github.thxmasj.backend.diagram.StateDiagramFormatter;
import com.github.thxmasj.backend.diagram.SequenceDiagramFormatter;
import com.github.thxmasj.backend.helloworld.Greetings;
import com.github.thxmasj.backend.helloworld.api.Api;
import com.github.thxmasj.backend.http.inbox.HttpInbox;
import com.github.thxmasj.backend.mcp.McpServer;
import com.github.thxmasj.backend.templates.cardpayment.DummyTransitions;
import com.github.thxmasj.backend.templates.cardpayment.Identifiers;
import com.github.thxmasj.backend.templates.cardpayment.MerchantState;
import com.github.thxmasj.backend.templates.cardpayment.MerchantTransitions;
import com.github.thxmasj.backend.templates.cardpayment.PaymentState;
import com.github.thxmasj.backend.transport.inbox.InboxMessageIds;
import com.github.thxmasj.backend.transport.inbox.InboxRouting;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/// Generates the diagrams of the documentation site into `docs/images`. Run from the repository root, in a clone of
/// the repository: each diagram is signed `generated from <class>@<revision>`, with the class its model is in and the
/// commit checked out, which is followed by `-dirty` if the working tree has changes.
public class Main {

  private static final String directory = "docs/images/";

  private static String revision;

  static void main() throws IOException {
    revision = revision();
    httpOutbox();
    httpInbox();
    sequenceDiagrams();
    diagramExamples();
    cardPayments();
    helloWorld();
    backoffice();
    mcp();
    modules();
  }

  /// The examples of the HTTP outbox page, each drawn under its code
  private static void httpOutbox() throws IOException {
    var name = "com.github.thxmasj.backend.http.outbox";
    var notification = DocExamples.MerchantNotification;
    stateDiagram(name + ".MerchantNotification", notification, DocExamples.class);
    var authorisation = DocExamples.Authorisation;
    stateDiagram(name + ".Authorisation", authorisation, DocExamples.class);
  }

  /// The examples of the HTTP inbox page, each drawn under its code, and how a rollback finds the request and the
  /// events it rolls back
  private static void httpInbox() throws IOException {
    var name = "com.github.thxmasj.backend.http.inbox";
    var placeOrder = DocExamples.PlaceOrder;
    stateDiagram(name + ".PlaceOrder", placeOrder, DocExamples.class);
    var enrolmentResult = DocExamples.EnrolmentResultReceived;
    stateDiagram(name + ".EnrolmentResultReceived", enrolmentResult, DocExamples.class);
    stateDiagram(name + ".PayInvoice", DocExamples.PayInvoice, DocExamples.class);
    var withRollback = DocExamples.PlaceOrderWithRollback;
    stateDiagram(name + ".PlaceOrderWithRollback", withRollback, DocExamples.class);
    stateDiagram(name + ".RequestRouting", HttpInbox.of(List.of(withRollback)).requestRouting(), InboxRouting.class);
    stateDiagram(MessageIds, InboxMessageIds.class);
    graphviz("http-inbox-rollback.dot", name + ".Rollback");
  }

  /// The example of a sequence diagram on the diagrams page, with the entity types of its state machine, from which the
  /// routing of the inbox request, which isn't stored, is deduced: a payment of the card payment template, requested
  /// from the inbox, and authenticated and authorised by outbox requests, in three transactions
  private static void sequenceDiagrams() throws IOException {
    var name = "com.github.thxmasj.backend.diagram.sequence.";
    var entityTypes = EntityType.reachable(DocExamples.PaymentInbox.entityTypes());
    sequenceDiagram(
        name + "Payment",
        entityTypes,
        log(DocExamples.CardPayments.payment(),
            at(1, "Payment request validated"), at(2, "Authorization requested"), at(3, "Authorization approved")),
        log(DocExamples.PaymentRequest, at(1, "Request accepted"), at(2, "Request completed")),
        log(entityType(entityTypes, "Authentication"), at(1, "Request dispatched"), at(2, "Request accepted")),
        log(entityType(entityTypes, "Authorisation"), at(2, "Request dispatched"), at(3, "Request accepted")),
        // Opened before the payment, by the cut-off of the previous settlement
        log(DocExamples.CardPayments.settlement(), at(0, "Settlement opened"), at(3, "Merchant credited"))
    );
  }

  /// The examples of the state and entity relationship diagrams on the diagrams page, of the bounded context of the
  /// payment of the sequence diagram example: the main path of a payment, from its request to its authorisation, and
  /// the relations of the payments, merchants and settlements, without the inbox and outbox requests
  private static void diagramExamples() throws IOException {
    var name = "com.github.thxmasj.backend.diagram.";
    var cardPayments = DocExamples.CardPayments;
    System.out.println(new StateDiagramFormatter(cardPayments.payment())
        .only(PaymentState.ProcessingAuthentication, PaymentState.ProcessingAuthorisation, PaymentState.Authorised)
        .generatedFrom(DocExamples.class.getName(), revision)
        .formatToImage(new File(directory, name + "state.Payment.svg")));
    System.out.println(new EntityRelationshipDiagramFormatter(name + "cardpayment", cardPayments.entityTypes())
        .only(cardPayments.merchant(), cardPayments.payment(), cardPayments.settlement())
        .compact()
        .generatedFrom(DocExamples.class.getName(), revision)
        .formatToImage(directory));
  }

  private static EntityType entityType(List<EntityType> entityTypes, String name) {
    return entityTypes.stream().filter(m -> m.name().equals(name)).findFirst().orElseThrow();
  }

  /// The logs are written out in [#sequenceDiagrams()], so the diagram is signed with this class
  private static void sequenceDiagram(String fileName, List<? extends EntityType> entityTypes, EventLog log, EventLog... related)
      throws IOException {
    var formatter = new SequenceDiagramFormatter(log, List.of(related), entityTypes)
        .generatedFrom(Main.class.getName(), revision);
    System.out.println(formatter.formatToImage(new File(directory, fileName + ".svg")));
  }

  private static void cardPayments() throws IOException {
    var name = "com.github.thxmasj.backend.templates.cardpayment";
    var cardPayments = DummyTransitions.cardPayments();
    stateDiagram(name + ".Payment", cardPayments.payment(), DummyTransitions.class);
    stateDiagram(name + ".Settlement", cardPayments.settlement(), DummyTransitions.class);
    // The creation of a merchant, which the README shows next to its transitions
    System.out.println(new StateDiagramFormatter(cardPayments.merchant())
        .only(MerchantState.Active, MerchantState.Rejected)
        .generatedFrom(MerchantTransitions.class.getName(), revision)
        .formatToImage(new File(directory, name + ".MerchantCreation.svg")));
    erDiagram(name, cardPayments.entityTypes(), DummyTransitions.class);
    stateDiagram(Ids, Identifiers.class);
  }

  private static void helloWorld() throws IOException {
    var name = "com.github.thxmasj.backend.helloworld";
    stateDiagram(name + ".Greeting", Greetings.Greeting, Greetings.class);
    stateDiagram(name + ".api.GreetingRequest", Api.GreetingRequest, Api.class);
    erDiagram(name, Api.Inbox.entityTypes(), Api.class);
  }

  private static void backoffice() throws IOException {
    // The entity type doesn't depend on the configuration, which is only used when a request is handled
    var config = new Backoffice.Config(URI.create("https://backoffice.example.com"), URI.create("https://login.example.com"), "backoffice", null, "openid", "roles", Set.of("backoffice"), Duration.ofHours(8));
    var backoffice = new Backoffice("Example", config, null, "example", List.of());
    stateDiagram("com.github.thxmasj.backend.backoffice.BackofficeSession", backoffice.sessionEntityType(), Backoffice.class);
  }

  /// The tool call of an MCP server which is a protected resource, as only one exchanges tokens. The server fetches the
  /// keys of the authorization server when it is created, which are served here, from localhost, for the time it takes.
  /// The entity type doesn't depend on the rest of the configuration nor the tools, which are only used when a request
  /// is handled.
  private static void mcp() throws IOException {
    var jwks = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("localhost", 0), 0);
    byte[] keys = jwks().getBytes(StandardCharsets.UTF_8);
    jwks.createContext("/jwks.json", exchange -> {
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, keys.length);
      exchange.getResponseBody().write(keys);
      exchange.close();
    });
    jwks.start();
    try {
      var resource = new McpServer.ProtectedResource(
          URI.create("https://mcp.orders.example.com/mcp"),
          URI.create("https://idp.example.com"),
          URI.create("http://localhost:" + jwks.getAddress().getPort() + "/jwks.json"),
          new McpServer.TokenExchange(URI.create("https://idp.example.com/token"), "orders-mcp", "secret", "https://orders.example.com")
      );
      var config = new McpServer.Config(URI.create("https://orders.example.com"), Set.of(), Duration.ofSeconds(25), Optional.of(resource));
      var mcpServer = new McpServer("Example", config, List.of());
      stateDiagram("com.github.thxmasj.backend.mcp.McpToolCall", mcpServer.toolCallEntityType(), McpServer.class);
    } finally {
      jwks.stop(0);
    }
  }

  /// A JWK set of a public RSA key, generated for the diagram of the MCP server
  private static String jwks() {
    try {
      var generator = java.security.KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      var key = (java.security.interfaces.RSAPublicKey) generator.generateKeyPair().getPublic();
      return "{\"keys\": [{\"kty\": \"RSA\", \"kid\": \"diagram\", \"n\": \"" + base64Url(key.getModulus())
          + "\", \"e\": \"" + base64Url(key.getPublicExponent()) + "\"}]}";
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /// The unsigned big-endian bytes of the number, base64url-encoded, as RFC 7518 section 6.3.1 has them
  private static String base64Url(java.math.BigInteger number) {
    byte[] bytes = number.toByteArray();
    if (bytes[0] == 0)
      bytes = java.util.Arrays.copyOfRange(bytes, 1, bytes.length);
    return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /// The graph of the modules of the library, from the modules on the class path
  private static void modules() throws IOException {
    var dot = ModuleGraph.of(Path.of(".")).dot();
    System.out.println(new GraphvizFormatter(dot, ModuleGraph.LEGEND)
        .generatedFrom(ModuleGraph.class.getName(), revision)
        .formatToImage(new File(directory, "com.github.thxmasj.backend.modules.svg")));
  }

  /// The diagram of the entity type, signed with the class it is created in
  private static void stateDiagram(EntityType entityType, Class<?> source) throws IOException {
    System.out.println(new StateDiagramFormatter(entityType).generatedFrom(source.getName(), revision).formatToImage(directory));
  }

  /// For the entity types of the apps, which are created with `EntityType.of` and so would be named after the
  /// package of the core library
  private static void stateDiagram(String fileName, EntityType entityType, Class<?> source) throws IOException {
    var formatter = new StateDiagramFormatter(entityType).generatedFrom(source.getName(), revision);
    System.out.println(formatter.formatToImage(new File(directory, fileName + ".svg")));
  }

  /// A diagram drawn by hand in Graphviz, from a resource next to this class
  private static void graphviz(String resource, String fileName) throws IOException {
    try (var source = Main.class.getResourceAsStream(resource)) {
      if (source == null)
        throw new IOException("No resource " + resource);
      // Signed with the path of the resource, as the diagram isn't drawn from a class
      var path = Main.class.getPackageName().replace('.', '/') + "/" + resource;
      var formatter = new GraphvizFormatter(new String(source.readAllBytes(), StandardCharsets.UTF_8))
          .generatedFrom(path, revision);
      System.out.println(formatter.formatToImage(new File(directory, fileName + ".svg")));
    }
  }

  /// The diagram of the bounded context, signed with the class its entity types are given to the state machine in
  private static void erDiagram(String name, List<EntityType> entityTypes, Class<?> source) throws IOException {
    System.out.println(new EntityRelationshipDiagramFormatter(name, entityTypes)
        .compact()
        .generatedFrom(source.getName(), revision)
        .formatToImage(directory));
  }

  /// The commit checked out, abbreviated, followed by `-dirty` if the working tree has changes
  private static String revision() throws IOException {
    var commit = git("rev-parse", "--short", "HEAD");
    return git("status", "--porcelain").isEmpty() ? commit : commit + "-dirty";
  }

  private static String git(String... arguments) throws IOException {
    var command = new ArrayList<String>();
    command.add("git");
    command.addAll(List.of(arguments));
    var git = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    String output;
    try (var input = git.getInputStream()) {
      output = new String(input.readAllBytes(), StandardCharsets.UTF_8).strip();
    }
    try {
      if (git.waitFor() != 0)
        throw new IOException(String.join(" ", command) + " failed with exit code " + git.exitValue()
            + ": the diagrams are generated in a clone of the repository, to be signed with its revision");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while waiting for git", e);
    }
    return output;
  }

}
