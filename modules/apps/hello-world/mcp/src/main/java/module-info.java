module com.github.thxmasj.backend.helloworld.mcp {
  requires com.github.thxmasj.backend.helloworld.api;
  requires com.github.thxmasj.backend.mcp;
  // The databases are found by the core with the service loader, as selected by configuration
  requires com.github.thxmasj.backend.database.mssql;
}
