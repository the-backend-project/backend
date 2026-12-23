/// The MCP server of an application: an application of its own, which serves the requests of the application's HTTP API
/// as tools to agents, and calls the API when an agent calls a tool.
module com.github.thxmasj.backend.mcp {
  requires transitive com.github.thxmasj.backend.http.inbox;
  // A tool call is sent to the application by an outbox request
  requires com.github.thxmasj.backend.http.outbox;
  // The constraints of a content class are put in its schema if the application has Bean Validation
  requires static jakarta.validation;

  exports com.github.thxmasj.backend.mcp;
  // The data of the events of the tool calls are records of the package, which Jackson reads and writes
  opens com.github.thxmasj.backend.mcp to tools.jackson.databind;
}
