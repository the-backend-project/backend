package com.github.thxmasj.backend.database.mssql;

import com.github.thxmasj.backend.core.database.Database;
import com.github.thxmasj.backend.core.database.DatabaseClient;
import com.github.thxmasj.backend.core.database.DatabaseClient.Config;
import com.github.thxmasj.backend.database.mssql.internal.CreateSchema;
import com.github.thxmasj.backend.database.mssql.internal.GrantRead;
import com.microsoft.sqlserver.jdbc.SQLServerDataSource;
import java.sql.SQLException;
import java.util.Set;
import javax.sql.DataSource;
import reactor.core.publisher.Mono;

/// SQL Server, including Azure SQL
public class MssqlDatabase implements Database {

  /// The transient errors of Azure SQL that a client should try again after
  /// ([Troubleshoot transient connection errors](https://learn.microsoft.com/azure/azure-sql/database/troubleshoot-common-errors-issues#transient-fault-error-messages-40197-40613-and-others)):
  /// 40613, the database is not available, as while it resumes, 40197 and 40501, the service is busy or failed to
  /// process the request, and 49918 to 49920, not enough resources. Not 4060, the database can't be opened, which a
  /// wrong database name gives too.
  private static final Set<Integer> UnavailableErrors = Set.of(40613, 40197, 40501, 49918, 49919, 49920);

  @Override
  public String name() {
    return "mssql";
  }

  @Override
  public boolean isProduct(String productName) {
    return productName.equals("Microsoft SQL Server");
  }

  @Override
  public DataSource dataSource(Config config) {
    SQLServerDataSource ds = new SQLServerDataSource();
    ds.setServerName(config.host());
    ds.setPortNumber(config.port());
    ds.setEncrypt("true");
    ds.setLoginTimeout(30);
    ds.setDatabaseName(config.name());
    ds.setHostNameInCertificate("*.database.windows.net");
    ds.setQueryTimeout((int)config.queryTimeout().toSeconds());
    ds.setTrustServerCertificate(config.trustServerCertificate());
    switch (config.authentication()) {
      case SqlPassword -> {
        ds.setUser(config.user());
        ds.setPassword(config.password());
      }
      case ActiveDirectoryServicePrincipal -> {
        // Needs azure-identity at runtime, which the driver loads when connecting
        if (config.user() == null || config.password() == null)
          throw new IllegalArgumentException("Authentication " + config.authentication() + " needs the client id as user and the client secret as password");
        ds.setAuthentication(config.authentication().name());
        ds.setUser(config.user());
        ds.setPassword(config.password());
      }
      case ActiveDirectoryManagedIdentity -> {
        if (config.password() != null)
          throw new IllegalArgumentException("Authentication " + config.authentication() + " takes no password");
        // The client id of a user-assigned managed identity, or none for the system-assigned one. The tokens are
        // fetched here rather than by the driver, which would need azure-identity for that.
        ds.setAccessTokenCallback(new ManagedIdentityTokens(config.user()));
      }
      case ActiveDirectoryAccessToken -> {
        if (config.user() != null || config.password() == null)
          throw new IllegalArgumentException("Authentication " + config.authentication() + " needs the access token as password, and no user");
        ds.setAccessToken(config.password());
      }
    }
    return ds;
  }

  @Override
  public DatabaseClient client(DataSource dataSource) {
    return new MssqlClient(dataSource);
  }

  @Override
  public Mono<Integer> createSchema(DataSource schemaDataSource, String schemaName, String role) {
    return new CreateSchema(schemaName, role).execute(schemaDataSource);
  }

  @Override
  public Mono<Void> grantRead(DataSource schemaDataSource, String schemaName, String role) {
    return new GrantRead(schemaName, role).execute(schemaDataSource);
  }

  /// Also the errors of an Azure SQL database that is unavailable for now, by their error numbers, e.g. while a
  /// serverless database resumes from auto-pause
  @Override
  public boolean isUnavailable(Throwable error) {
    for (Throwable e = error; e != null; e = e.getCause()) {
      if (e instanceof SQLException sqlException && UnavailableErrors.contains(sqlException.getErrorCode()))
        return true;
    }
    return Database.super.isUnavailable(error);
  }

}
