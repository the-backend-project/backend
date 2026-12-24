module com.github.thxmasj.backend.http.inbox {
  requires transitive com.github.thxmasj.backend.http;
  // The HTTP inbox requests are built on transport-inbox, and expose its types, e.g. Authorization, RoutedRequest,
  // MessageId and ReplyEventType, the supertype of ResponseEventType
  requires transitive com.github.thxmasj.backend.transport.inbox;
  // The claims of an ID token are given as a JWTClaimsSet
  requires transitive com.nimbusds.jose.jwt;
  // A NettyHttpServer can be given options of a reactor-netty server
  requires transitive reactor.netty.core;
  requires transitive reactor.netty.http;
  requires java.net.http;
  requires io.netty.buffer;
  requires io.netty.codec.http;
  requires io.netty.common;
  requires io.netty.transport;
  requires static jakarta.annotation;
  // The constraints of a content class are put in its schema if the application has Bean Validation
  requires static jakarta.validation;

  exports com.github.thxmasj.backend.http.inbox;
}
