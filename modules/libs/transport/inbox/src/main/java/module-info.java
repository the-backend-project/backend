/// The inbox: receives the messages of a transport, e.g. HTTP or a message broker, deduplicates them by their message id,
/// and gives the outcome of each, which the transport acts on.
module com.github.thxmasj.backend.transport.inbox {
  requires transitive com.github.thxmasj.backend.core;

  exports com.github.thxmasj.backend.transport.inbox;
}
