package com.github.thxmasj.backend.http.outbox;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.thxmasj.backend.http.HttpRequest;
import com.github.thxmasj.backend.http.HttpRequest.Method;
import com.github.thxmasj.backend.http.outbox.HttpClient.ConnectionDroppedException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/// A connection the peer closes after it was made, before the response came, is told as a
/// [ConnectionDroppedException] by both HTTP clients, as the request may have been sent and handled
class DroppedConnectionTest {

  private ServerSocket server;
  private Thread acceptor;

  /// A server which reads the start of each request and closes the connection without answering
  @BeforeEach
  void startServer() throws IOException {
    // The address of the URI, whether the JVM prefers IPv4 or IPv6
    server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    acceptor = Thread.ofVirtual().start(() -> {
      while (!server.isClosed()) {
        try (Socket socket = server.accept()) {
          InputStream in = socket.getInputStream();
          in.read(new byte[1024]);
        } catch (IOException _) {
          // Closed by the test
        }
      }
    });
  }

  @AfterEach
  void stopServer() throws Exception {
    server.close();
    acceptor.join(Duration.ofSeconds(5));
  }

  private HttpRequest<byte[]> request() {
    return new HttpRequest<>(Method.GET, URI.create("http://127.0.0.1:" + server.getLocalPort() + "/"));
  }

  @Test
  void jdkClientTellsADroppedConnection() {
    var e = assertThrows(
        RuntimeException.class,
        () -> new JdkHttpClient().exchange(request(), Duration.ofSeconds(1)).block(Duration.ofSeconds(10))
    );
    assertInstanceOf(ConnectionDroppedException.class, e, () -> e.toString());
  }

  @Test
  void nettyClientTellsADroppedConnection() {
    var client = new NettyHttpClient(new NettyHttpClientBuilder().build());
    var e = assertThrows(
        RuntimeException.class,
        () -> client.exchange(request(), Duration.ofSeconds(1)).block(Duration.ofSeconds(10))
    );
    assertInstanceOf(ConnectionDroppedException.class, e, () -> e.toString());
  }

}
