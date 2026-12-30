package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.javalin.config.JavalinConfig;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * A request is answered only after its small body has arrived, whether or not anything reads that
 * body, so the connection is not reset under the client on Windows (#407, #670). Synthetic data
 * only.
 */
class RefusedBodyTest extends ScheduleApiTestBase {

  @Override
  void routes(JavalinConfig cfg) {
    cfg.routes.post("/api/test/unread", ctx -> ctx.json(Map.of()));
    cfg.routes.post(
        "/api/test/upload", ctx -> ctx.json(Map.of("files", ctx.uploadedFiles("file").size())));
    cfg.routes.post(
        "/api/test/boom",
        ctx -> {
          throw new IllegalStateException("CANARY_MEMO");
        });
  }

  @ParameterizedTest
  @CsvSource({
    "/api/bills/CANARY_UID/enter, 415", // refused by the handler, on its headers
    "/api/no-such-route, 404", // no handler at all
    "/api/test/unread, 200", // a handler that succeeds and never reads a body
    "/api/test/boom, 500",
  })
  void anAnswerWaitsForABodyThatArrivesLate(String path, int status) throws Exception {
    try (Socket socket = new Socket("127.0.0.1", app.port())) {
      OutputStream out = socket.getOutputStream();
      InputStream in = socket.getInputStream();
      out.write(head(path).getBytes(StandardCharsets.ISO_8859_1));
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
      assertTrue(response.startsWith("http/1.1 " + status), response);
      assertFalse(response.contains("connection: close"), response);
    }
  }

  @Test
  void aRefusalDoesNotWaitForeverForABodyThatNeverArrives() throws Exception {
    try (Socket socket = new Socket("127.0.0.1", app.port())) {
      socket
          .getOutputStream()
          .write(head("/api/bills/CANARY_UID/enter").getBytes(StandardCharsets.ISO_8859_1));
      socket.setSoTimeout(30_000);
      byte[] buffer = new byte[4096];
      int read = socket.getInputStream().read(buffer);
      String response = new String(buffer, 0, Math.max(read, 0), StandardCharsets.UTF_8);
      assertTrue(response.startsWith("HTTP/1.1 415"), response);
    }
  }

  @Test
  void anAnswerToAnUploadThatWasReadDoesNotWait() throws Exception {
    HttpRequest upload =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/api/test/upload"))
            .header("Content-Type", "multipart/form-data; boundary=b")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    "--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"f\"\r\n\r\n"
                        + "CANARY_MEMO\r\n--b--\r\n"))
            .build();
    long start = System.nanoTime();
    HttpResponse<String> r = http.send(upload, HttpResponse.BodyHandlers.ofString());
    long millis = (System.nanoTime() - start) / 1_000_000;
    assertEquals("{\"files\":1}", r.body());
    assertTrue(millis < 4000, "waited for a body that had already been read: " + millis + " ms");
  }

  private String head(String path) {
    return "POST "
        + path
        + " HTTP/1.1\r\nHost: 127.0.0.1:"
        + app.port()
        + "\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\n";
  }
}
