package com.github.thxmasj.backend.http.outbox;

import static com.github.thxmasj.backend.http.outbox.HttpEventTypes.ConnectionDropped;
import static com.github.thxmasj.backend.http.outbox.HttpEventTypes.ConnectionFailed;
import static com.github.thxmasj.backend.http.outbox.HttpEventTypes.NoAccessToken;
import static com.github.thxmasj.backend.http.outbox.HttpEventTypes.ResponseTooLarge;
import static com.github.thxmasj.backend.transport.outbox.EventTypes.TimeoutExpired;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.thxmasj.backend.core.DataType;
import com.github.thxmasj.backend.http.Headers;
import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.HttpResponse;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

public class HttpTransportTest {

  private final HttpTransport<String> transport = new HttpTransport<>((_, _) -> Mono.empty(), DataType.string());

  /// A timeout of the HTTP client is told as a timeout, at once, not at the inflight timeout
  @Test
  public void clientTimeoutIsATimeout() {
    assertEquals(TimeoutExpired, transport.failure(new HttpClient.TimeoutException(Duration.ofSeconds(3), null)));
  }

  @Test
  public void connectFailureIsConnectionFailed() {
    assertEquals(ConnectionFailed, transport.failure(new ConnectException("Connection refused")));
  }

  /// A request for which no access token could be had isn't sent
  @Test
  public void missingAccessTokenIsNoAccessToken() {
    assertEquals(NoAccessToken, transport.failure(new HttpClient.NoAccessTokenException(new IllegalStateException("No token"))));
  }

  /// The request may have been sent and handled, unlike one whose connection failed
  @Test
  public void droppedConnectionIsConnectionDropped() {
    assertEquals(ConnectionDropped, transport.failure(new HttpClient.ConnectionDroppedException(new IOException("Connection reset"))));
  }

  /// The request was sent and handled, but its response wasn't read
  @Test
  public void responseTooLargeIsResponseTooLarge() {
    assertEquals(ResponseTooLarge, transport.failure(new HttpClient.ResponseTooLargeException(1000)));
  }

  /// Left to the outbox, which takes it as a request which may have been sent
  @Test
  public void otherFailureIsNotToldApart() {
    assertNull(transport.failure(new IllegalStateException("Unexpected")));
  }

  @Test
  public void failuresAreToldBySent() {
    assertEquals(List.of(ConnectionFailed, NoAccessToken), transport.notSent());
    assertEquals(List.of(ConnectionDropped, ResponseTooLarge), transport.maybeSent());
  }

  /// The payload is marshalled for the client, which may wait for an access token as long as it is given
  @Test
  public void requestIsSentWithItsPayloadMarshalled() {
    var sent = new AtomicReference<HttpRequest<byte[]>>();
    var maxWait = new AtomicReference<Duration>();
    var transport = new HttpTransport<>((request, wait) -> {
      sent.set(request);
      maxWait.set(wait);
      return Mono.just(new HttpResponse<byte[]>(200, "OK"));
    }, DataType.string());
    var response = transport.send(HttpRequest.create(Method.POST, URI.create("http://localhost/"), "Hello"), Duration.ofSeconds(5)).block();
    assertEquals(200, response.statusCode());
    assertEquals("Hello", new String(sent.get().body()));
    assertEquals(Duration.ofSeconds(5), maxWait.get());
  }

  /// A request without a payload, e.g. a GET request, is sent without a body, whatever the payload type
  @Test
  public void requestWithoutPayloadIsSentWithoutBody() {
    var sent = new AtomicReference<HttpRequest<byte[]>>();
    var transport = new HttpTransport<>((request, _) -> {
      sent.set(request);
      return Mono.just(new HttpResponse<byte[]>(200, "OK"));
    }, DataType.string());
    var request = HttpRequest.create(Method.GET, URI.create("http://localhost/"), Headers.of(), (String) null);
    assertEquals(request, transport.checked(request));
    var response = transport.send(request, Duration.ofSeconds(5)).block();
    assertEquals(200, response.statusCode());
    assertNull(sent.get().body());
  }

  /// A request whose payload can't be marshalled would fail the same way at every attempt, so it isn't sent
  @Test
  public void requestWhosePayloadCantBeMarshalledIsRefused() {
    var transport = new HttpTransport<>((_, _) -> Mono.empty(), unmarshallable());
    var request = HttpRequest.create(Method.POST, URI.create("http://localhost/"), "payload");
    var e = assertThrows(IllegalArgumentException.class, () -> transport.checked(request));
    assertTrue(e.getMessage().contains("can't be marshalled"), e.getMessage());
    assertTrue(e.getCause() instanceof IllegalStateException, String.valueOf(e.getCause()));
  }

  /// A payload type whose marshalling fails
  static DataType<String> unmarshallable() {
    return new DataType<>() {
      @Override
      public String name() {
        return "unmarshallable";
      }

      @Override
      public String unmarshal(byte[] value) {
        return new String(value);
      }

      @Override
      public byte[] marshal(String value) {
        throw new IllegalStateException("Can't marshal " + value);
      }
    };
  }

  /// A request with a header the client adds itself would be sent with both, so it isn't sent
  @Test
  public void requestWithAHeaderTheClientAddsIsRefused() {
    HttpClient client = new HttpClient() {
      @Override
      public Mono<HttpResponse<byte[]>> exchange(HttpRequest<byte[]> message, Duration maxWait) {
        return Mono.empty();
      }

      @Override
      public Set<String> fixedHeaders() {
        return Set.of("Authorization");
      }
    };
    var transport = new HttpTransport<>(client, DataType.string());
    var request = HttpRequest.create(Method.GET, URI.create("http://localhost/"), Headers.of("Authorization", "Bearer x"), (String) null);
    var e = assertThrows(IllegalArgumentException.class, () -> transport.checked(request));
    assertTrue(e.getMessage().contains("Authorization"), e.getMessage());
    var without = HttpRequest.create(Method.GET, URI.create("http://localhost/"), Headers.of(), (String) null);
    assertEquals(without, transport.checked(without));
  }

}
