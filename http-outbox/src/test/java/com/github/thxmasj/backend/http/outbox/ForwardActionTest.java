package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.thxmasj.backend.http.HttpClient;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

public class ForwardActionTest {

  record Client(Optional<Duration> timeout) implements HttpClient {
    @Override public Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message) {return Mono.never();}
  }

  /// The forward action gives its outcome within the timeout of its client, if the client has one
  @Test
  public void timeoutIsTheTimeoutOfTheForwarder() {
    assertEquals(Duration.ofSeconds(3), new ForwardAction(new Client(Optional.of(Duration.ofSeconds(3)))).timeout());
  }

  @Test
  public void timeoutIsTheDefaultOfAnActionIfTheForwarderHasNone() {
    assertEquals(Duration.ofMillis(1500), new ForwardAction(new Client(Optional.empty())).timeout());
  }

}
