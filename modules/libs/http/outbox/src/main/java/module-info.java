/// The HTTP outbox: dispatches HTTP requests from the transitions of a state machine, with the outbox of
/// transport-outbox and the HTTP clients that send them.
module com.github.thxmasj.backend.http.outbox {
  requires transitive com.github.thxmasj.backend.http;
  // The outbox requests are those of transport-outbox, with HTTP requests as their messages
  requires transitive com.github.thxmasj.backend.transport.outbox;
  // A NettyHttpClient is created from a reactor-netty client
  requires transitive reactor.netty.core;
  requires transitive reactor.netty.http;
  requires io.netty.buffer;
  requires io.netty.common;
  requires io.netty.codec.http;
  requires io.netty.codec.http2;
  requires io.netty.handler;
  requires io.netty.resolver;
  requires io.netty.transport;
  requires java.net.http;
  // Signs the client assertions of private_key_jwt and the DPoP proofs, with the JDK's own cryptography
  requires com.nimbusds.jose.jwt;

  exports com.github.thxmasj.backend.http.outbox;
}
