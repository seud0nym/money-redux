package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/**
 * A request refused on its headers is answered only after its small body has arrived, so the
 * connection is not reset under the client on Windows (#407). Synthetic data only.
 */
class RefusedBodyTest extends ScheduleApiTestBase {

  @Test
  void aRefusalWaitsForABodyThatArrivesLate() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", app.port())) {
      OutputStream out = socket.getOutputStream();
      InputStream in = socket.getInputStream();
      out.write(head().getBytes(StandardCharsets.ISO_8859_1));
      // Long enough for a slow first request to have been answered, had the server not been
      // waiting.
      socket.setSoTimeout(2000);
      assertThrows(SocketTimeoutException.class, in::read, "no answer before the body");

      out.write("hello".getBytes(StandardCharsets.ISO_8859_1));
      socket.setSoTimeout(5000);
      byte[] buffer = new byte[4096];
      int read = in.read(buffer);
      String response =
          new String(buffer, 0, Math.max(read, 0), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
      assertTrue(response.startsWith("http/1.1 415"), response);
      assertFalse(response.contains("connection: close"), response);
    }
  }

  @Test
  void aRefusalDoesNotWaitForeverForABodyThatNeverArrives() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", app.port())) {
      socket.getOutputStream().write(head().getBytes(StandardCharsets.ISO_8859_1));
      socket.setSoTimeout(30_000);
      byte[] buffer = new byte[4096];
      int read = socket.getInputStream().read(buffer);
      String response = new String(buffer, 0, Math.max(read, 0), StandardCharsets.UTF_8);
      assertTrue(response.startsWith("HTTP/1.1 415"), response);
    }
  }

  private String head() {
    return "POST /api/bills/CANARY_UID/enter HTTP/1.1\r\nHost: 127.0.0.1:"
        + app.port()
        + "\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\n";
  }
}
