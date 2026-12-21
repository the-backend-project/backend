package com.github.thxmasj.backend.backoffice;

import com.github.thxmasj.backend.core.EntityType;
import com.github.thxmasj.backend.core.JsonLinesListener;
import com.github.thxmasj.backend.core.Migration;
import com.github.thxmasj.backend.core.StateMachine;
import com.github.thxmasj.backend.core.database.DataSourceBuilder;
import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.http.inbox.HttpServer;
import com.github.thxmasj.backend.http.inbox.NettyHttpServer;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

/// Runs the backoffice of an application as an application of its own, following the conventions of the apps: it is
/// configured by environment variables, serves HTTP on `$PORT` until terminated, and has a migrate admin process.
///
/// An application's backoffice is a module of its own, depending on the module of the application's API for its entity
/// types, those of its domain and of the requests of the API, whose main method is one line:
///
/// ```java
/// public static void main(String[] args) {
///   BackofficeApp.run("Orders", "orders", Api.Inbox.entityTypes(), args, System.getenv());
/// }
/// ```
///
/// - `serve` (the default) serves the backoffice, with its sessions in its own schema, `DATABASE_SCHEMA`, and the
///   entities of the application read from the application's schema, `APPLICATION_SCHEMA`.
/// - `migrate`, as an administrator, creates the backoffice's schema for the role `DATABASE_ROLE`, and grants the role
///   read access to the application's schema, which the application's migrate admin process created. It reads only
///   the settings of the database and `APPLICATION_SCHEMA`, and waits for the database if it is not available yet
///   (see [Migration]).
public final class BackofficeApp {

  private BackofficeApp() {}

  /// What the backoffice app is configured to serve with, by environment variables (12-factor III)
  ///
  /// @param database          the name of the database, `mssql` or `pgsql`
  /// @param schema            the backoffice's own schema, with its sessions
  /// @param applicationSchema the application's schema, which the backoffice reads
  /// @param backoffice        how users sign in
  public record Config(
      int port,
      String database,
      DatabaseClient.Config databaseConfig,
      String schema,
      String applicationSchema,
      Backoffice.Config backoffice
  ) {

    /// @param defaultApplicationSchema the application's default schema. The backoffice's own schema defaults to it
    ///                                 with `_backoffice` added.
    public static Config fromEnvironment(Map<String, String> env, String defaultApplicationSchema) {
      String database = env.getOrDefault("DATABASE", "mssql");
      String applicationSchema = applicationSchemaOf(env, defaultApplicationSchema);
      return new Config(
          Integer.parseInt(env.getOrDefault("PORT", "8080")),
          database,
          DatabaseClient.Config.fromEnvironment(env, database),
          env.getOrDefault("DATABASE_SCHEMA", defaultSchema(applicationSchema)),
          applicationSchema,
          Backoffice.Config.fromEnvironment(env)
      );
    }

  }

  /// Runs the command of the arguments, `serve` or `migrate`. Exits the process if serving fails to start.
  ///
  /// @param service                  the name of the application, e.g. `Identity provider`
  /// @param defaultApplicationSchema the application's default schema, e.g. `identity_provider`
  /// @param applicationEntityTypes        the entity types of the application's state machine
  public static void run(
      String service,
      String defaultApplicationSchema,
      List<? extends EntityType> applicationEntityTypes,
      String[] args,
      Map<String, String> env
  ) {
    long t0 = System.nanoTime();
    String command = args.length == 0 ? "serve" : args[0];
    switch (command) {
      case "serve" -> {
        HttpServer.Listening server;
        StateMachine stateMachine;
        try {
          Config config = Config.fromEnvironment(env, defaultApplicationSchema);
          DataSource dataSource = new DataSourceBuilder(Database.named(config.database()), config.databaseConfig()).buildPooled();
          Backoffice backoffice = backoffice(service, config, dataSource, applicationEntityTypes);
          stateMachine = stateMachine(config, dataSource, backoffice);
          server = serve(config, stateMachine, backoffice);
        } catch (RuntimeException e) {
          // The workers of the state machine would keep the process running without serving
          e.printStackTrace();
          System.exit(1);
          return;
        }
        System.out.println("Listening on port " + server.port() + " after " + Duration.ofNanos(System.nanoTime() - t0).toMillis() + " ms");
        // A container runtime stops the process with SIGTERM, which runs the shutdown hooks
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
          try {
            server.close();
            System.out.println("Stopped listening");
          } catch (RuntimeException e) {
            System.err.println("Failed to stop listening: " + e);
          }
          try {
            stateMachine.close();
            System.out.println("Stopped state machine");
          } catch (Exception e) {
            System.err.println("Failed to stop state machine: " + e);
          }
        }));
        server.awaitClosed();
      }
      case "migrate" -> {
        String applicationSchema = applicationSchemaOf(env, defaultApplicationSchema);
        Migration.run(env, defaultSchema(applicationSchema), grantRead(applicationSchema));
      }
      default -> {
        System.err.println("Usage: backoffice [serve|migrate]");
        System.exit(2);
      }
    }
  }

  /// Creates the backoffice's schema if it does not exist, and fails if it exists with a different structure, and
  /// grants the role read access to the application's schema, as `migrate` does, but throws if it fails
  ///
  /// @param defaultApplicationSchema the application's default schema, e.g. `identity_provider`
  public static void migrate(Map<String, String> env, String defaultApplicationSchema) {
    String applicationSchema = applicationSchemaOf(env, defaultApplicationSchema);
    Migration.migrate(env, defaultSchema(applicationSchema), grantRead(applicationSchema));
  }

  private static String applicationSchemaOf(Map<String, String> env, String defaultApplicationSchema) {
    return env.getOrDefault("APPLICATION_SCHEMA", defaultApplicationSchema);
  }

  /// The backoffice's default schema
  private static String defaultSchema(String applicationSchema) {
    return applicationSchema + "_backoffice";
  }

  /// The step of the migration granting the backoffice's role read access to the application's schema
  private static Migration.Step grantRead(String applicationSchema) {
    return (database, dataSource, config) -> database.grantRead(dataSource, applicationSchema, config.role())
        .thenReturn("Granted " + config.role() + " read access to schema " + applicationSchema);
  }

  /// The model of the backoffice, reading the application's schema
  public static Backoffice backoffice(
      String service,
      Config config,
      DataSource dataSource,
      List<? extends EntityType> applicationEntityTypes
  ) {
    return new Backoffice(service, config.backoffice(), Database.of(dataSource).client(dataSource), config.applicationSchema(), applicationEntityTypes);
  }

  /// The backoffice's own state machine, of the model of the backoffice, in the backoffice's schema
  public static StateMachine stateMachine(Config config, DataSource dataSource, Backoffice backoffice) {
    return new StateMachine(
        null,
        backoffice.inbox().entityTypes(),
        dataSource,
        null, // The schema is created by the migrate admin process
        config.schema(),
        null,
        Clock.systemUTC(),
        // Writes the events to stdout for monitoring, e.g. the refused sign-ins as warnings
        new JsonLinesListener()
    );
  }

  /// Serves the backoffice: every request goes to the inbox of its state machine
  public static HttpServer.Listening serve(Config config, StateMachine stateMachine, Backoffice backoffice) {
    return new NettyHttpServer(stateMachine, backoffice.inbox()).listen(config.port());
  }

}
