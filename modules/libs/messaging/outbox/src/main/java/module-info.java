/// The outbox: dispatches messages from the transitions of a state machine, at least once or at most once, whatever
/// transport sends them, e.g. HTTP or a message broker. A transport implements [com.github.thxmasj.backend.messaging.outbox.Transport].
module com.github.thxmasj.backend.messaging.outbox {
  requires transitive com.github.thxmasj.backend.core;

  exports com.github.thxmasj.backend.messaging.outbox;
}
