/// The HTTP outbox: dispatches HTTP requests from the transitions of a state machine, with the outbox of
/// messaging-outbox and the HTTP clients that send them.
module com.github.thxmasj.backend.http.outbox {
  requires transitive com.github.thxmasj.backend.http;
  // The outbox requests are those of messaging-outbox, with HTTP requests as their messages
  requires transitive com.github.thxmasj.backend.messaging.outbox;
  // A NettyHttpClient is created from a reactor-netty client
  requires transitive reactor.netty.core;
  requires transitive reactor.netty.http;
  requires io.netty.buffer;
  requires io.netty.codec.http;
  requires io.netty.handler;
  requires io.netty.resolver;
  requires java.net.http;

  exports com.github.thxmasj.backend.http.outbox;
}
