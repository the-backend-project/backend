package com.github.thxmasj.backend.core.test;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.Listener;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.database.DataSourceBuilder;
import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.core.database.DatabaseClient.Config;
import com.github.thxmasj.backend.core.database.Parameter;
import com.github.thxmasj.backend.core.database.Row;
import com.github.thxmasj.backend.core.internal.ResolvedEntityTypes;
import com.github.thxmasj.backend.core.internal.database.Storage;
import com.github.thxmasj.backend.core.internal.database.StorageProvider;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import javax.sql.DataSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class Init {

  // The tests run on SQL Server by default, and on PostgreSQL with -Ddatabase=pgsql-jdbc or -Ddatabase=pgsql-r2dbc
  private static final Database database = Database.named(System.getProperty("database", "mssql"));

  static {
    TestDatabase.awaitStarted();
  }

  private static final boolean pgsql = database.name().startsWith("pgsql");
  private static final DataSource dataSource = new DataSourceBuilder(database, databaseConfig("testlogin", "Please_hide_me!")).build();
  // Shared by the state machines of the tests. Closing it does nothing, so that a state machine which is closed, or
  // closes its client as it can't be built, doesn't close it for the other tests.
  private static final DatabaseClient client = unclosable(database.client(databaseConfig("testlogin", "Please_hide_me!")));
  // Creates the schemas, without the rights of a superuser, which can run commands in the database's container
  private static final DataSource migrationDataSource =
      new DataSourceBuilder(database, databaseConfig("testadmin", "Please_hide_me_too!")).build();

  public static Database database() {
    return database;
  }

  /// A JDBC data source of the test database, also when the state machines use another driver
  public static DataSource dataSource() {
    return dataSource;
  }

  /// The client the state machines of the tests use
  public static DatabaseClient client() {
    return client;
  }

  /// A client of its own, e.g. for a second state machine of a test, as closing a state machine closes its client
  public static DatabaseClient newClient() {
    return database.client(databaseConfig("testlogin", "Please_hide_me!"));
  }

  /// The client, whose closing does nothing
  private static DatabaseClient unclosable(DatabaseClient client) {
    return new DatabaseClient() {
      @Override
      public <T> Mono<T> one(String name, String sql, Map<String, Parameter<?>> parameters, Function<Row, T> rowMapper) {
        return client.one(name, sql, parameters, rowMapper);
      }

      @Override
      public <T> Flux<T> all(String name, String sql, Map<String, Parameter<?>> parameters, Function<Row, T> rowMapper) {
        return client.all(name, sql, parameters, rowMapper);
      }

      @Override
      public Mono<Integer> update(String name, String sql, Map<String, Parameter<?>> parameters) {
        return client.update(name, sql, parameters);
      }
    };
  }

  public static DataSource migrationDataSource() {
    return migrationDataSource;
  }

  public static boolean pgsql() {
    return pgsql;
  }

  /// The storage of a schema in the test database
  public static Storage storage(String schemaName, List<? extends EntityType> entityTypes) {
    return StorageProvider.storage(database, client, ResolvedEntityTypes.of(entityTypes), schemaName, Clock.systemUTC());
  }

  public static StateMachine stateMachine(
      String schemaName,
      List<? extends EntityType> entityTypes
  ) {
    return stateMachine(schemaName, entityTypes, Clock.systemUTC());
  }

  public static StateMachine stateMachine(
      String schemaName,
      List<? extends EntityType> entityTypes,
      Clock clock
  ) {
    return stateMachine(schemaName, entityTypes, clock, new Logger("Test"));
  }

  public static StateMachine stateMachine(
      String schemaName,
      List<? extends EntityType> entityTypes,
      Clock clock,
      Listener listener
  ) {
    return stateMachine(schemaName, entityTypes, clock, listener, _ -> Mono.empty());
  }

  /// @param delayer delays the storing of a transaction's changes, see [StateMachine]
  public static StateMachine stateMachine(
      String schemaName,
      List<? extends EntityType> entityTypes,
      Clock clock,
      Listener listener,
      java.util.function.Function<List<String>, Mono<Void>> delayer
  ) {
    return stateMachine(schemaName, entityTypes, client, clock, listener, delayer);
  }

  /// @param client the client of the state machine, e.g. one wrapping [#client()] to see the queries it runs
  /// @param delayer delays the storing of a transaction's changes, see [StateMachine]
  public static StateMachine stateMachine(
      String schemaName,
      List<? extends EntityType> entityTypes,
      DatabaseClient client,
      Clock clock,
      Listener listener,
      java.util.function.Function<List<String>, Mono<Void>> delayer
  ) {
    return new StateMachine(
        delayer,
        entityTypes,
        database,
        client,
        migrationDataSource,
        schemaName,
        "Test", // role
        clock,
        listener
    );
  }

  /// A builder of a state machine of the test database, with a client of its own, as closing a state machine closes
  /// its client, which creates the schema
  public static StateMachine.Builder stateMachineBuilder(String schemaName, List<? extends EntityType> entityTypes) {
    return StateMachine.builder(entityTypes, database, newClient(), schemaName).createSchema(migrationDataSource, "Test");
  }

  public static StateMachine stateMachine(
      List<? extends EntityType> entityTypes
  ) {
    return stateMachine(UUID.randomUUID().toString(), entityTypes);
  }

  public static HttpServer httpServer() throws IOException {
    long t0 = System.currentTimeMillis();
    var server = HttpServer.create(new InetSocketAddress(0), 1);
    server.start();
    long t1 = System.currentTimeMillis();
    System.out.println("HTTP server started on port " + server.getAddress().getPort() + " in " + (t1 - t0) + "ms");
    return server;
  }

  public static HttpContext addDelayContext(HttpServer server, String path, Function<URI, Duration> delay) {
    return server.createContext(
        path,
        exchange -> {
          try {
            Thread.sleep(delay.apply(exchange.getRequestURI()));
          } catch (InterruptedException e) {
            throw new RuntimeException(e);
          }
          exchange.sendResponseHeaders(200, 0);
          exchange.getResponseBody().close();
          exchange.close();
        }
    );
  }

  public static void addDelayContext(HttpServer server, String path, Duration delay) {
    server.createContext(
        path,
        exchange -> {
          try {
            Thread.sleep(delay);
          } catch (InterruptedException e) {
            throw new RuntimeException(e);
          }
          exchange.sendResponseHeaders(200, 0);
          exchange.getResponseBody().close();
          exchange.close();
        }
    );
  }

  public static HttpContext addOkContext(HttpServer server, String path) {
    return server.createContext(
        path,
        exchange -> {
          exchange.sendResponseHeaders(200, 0);
          exchange.getResponseBody().close();
          exchange.close();
        }
    );
  }

  public static HttpContext addBadRequestContext(HttpServer server, String path) {
    return server.createContext(
        path,
        exchange -> {
          exchange.sendResponseHeaders(400, 0);
          exchange.getResponseBody().close();
          exchange.close();
        }
    );
  }

  public static HttpContext addInternalServerErrorContext(HttpServer server, String path) {
    return server.createContext(
        path,
        exchange -> {
          exchange.sendResponseHeaders(500, 0);
          exchange.getResponseBody().close();
          exchange.close();
        }
    );
  }

  private static Config databaseConfig(String username, String password) {
    return new Config(
        "localhost",
        pgsql ? 15432 : 11433,
        "work",
        username,
        password,
        true,
        10,
        Duration.ofSeconds(10)
    );
  }

}
