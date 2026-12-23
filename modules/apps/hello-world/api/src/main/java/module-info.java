// The backoffice of the application reads its entities with the entity types of the API, and the MCP server serves its
// requests as tools. They are not dependencies, so the compiler would warn that they are not found.
@SuppressWarnings("module")
module com.github.thxmasj.backend.helloworld.api {
  requires com.github.thxmasj.backend.helloworld;
  requires com.github.thxmasj.backend.database.mssql;
  requires com.github.thxmasj.backend.http.inbox;

  exports com.github.thxmasj.backend.helloworld.api to com.github.thxmasj.backend.helloworld.backoffice, com.github.thxmasj.backend.helloworld.mcp;
}
