package io.github.seud0nym.moneyredux.server;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Test helper: raw HTTP over a socket, so a test can send any Host or forwarding header. */
final class RawRequest {

  record Response(int status, String body) {
    String compactBody() {
      return body.replaceAll("\\s", "");
    }
  }

  private RawRequest() {}

  /**
   * A GET request.
   *
   * @param host the Host header, or null to send none (then HTTP/1.0 is used)
   * @param headers extra headers as name, value pairs
   */
  static Response get(int port, String path, String host, String... headers) throws IOException {
    StringBuilder req = new StringBuilder();
    req.append("GET ").append(path).append(host == null ? " HTTP/1.0" : " HTTP/1.1").append("\r\n");
    if (host != null) {
      req.append("Host: ").append(host).append("\r\n");
    }
    appendHeaders(req, headers);
    req.append("Connection: close\r\n\r\n");
    return exchange(port, req.toString());
  }

  /** A WebSocket upgrade request; the response status shows whether it was refused. */
  static Response upgrade(int port, String path, String host, String... headers)
      throws IOException {
    StringBuilder req = new StringBuilder();
    req.append("GET ").append(path).append(" HTTP/1.1\r\n");
    if (host != null) {
      req.append("Host: ").append(host).append("\r\n");
    }
    appendHeaders(req, headers);
    req.append("Upgrade: websocket\r\nConnection: Upgrade\r\n");
    req.append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n");
    return exchange(port, req.toString());
  }

  private static void appendHeaders(StringBuilder req, String[] headers) {
    for (int i = 0; i + 1 < headers.length; i += 2) {
      req.append(headers[i]).append(": ").append(headers[i + 1]).append("\r\n");
    }
  }

  private static Response exchange(int port, String request) throws IOException {
    try (Socket s = new Socket()) {
      s.connect(new InetSocketAddress("127.0.0.1", port), 3000);
      s.setSoTimeout(2000);
      s.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
      s.getOutputStream().flush();
      ByteArrayOutputStream all = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      try {
        int n;
        while ((n = s.getInputStream().read(buf)) > 0) {
          all.write(buf, 0, n);
        }
      } catch (SocketTimeoutException e) {
        // an accepted upgrade stays open; what was read so far is enough
      }
      String raw = all.toString(StandardCharsets.UTF_8);
      int split = raw.indexOf("\r\n\r\n");
      String head = split < 0 ? raw : raw.substring(0, split);
      String body = split < 0 ? "" : raw.substring(split + 4);
      int status = Integer.parseInt(head.split("\r\n")[0].split(" ")[1]);
      if (head.toLowerCase(Locale.ROOT).contains("transfer-encoding: chunked")) {
        body = dechunk(body);
      }
      return new Response(status, body);
    }
  }

  private static String dechunk(String body) {
    StringBuilder out = new StringBuilder();
    int pos = 0;
    while (pos < body.length()) {
      int eol = body.indexOf("\r\n", pos);
      if (eol < 0) {
        break;
      }
      int size = Integer.parseInt(body.substring(pos, eol).split(";")[0].trim(), 16);
      if (size == 0) {
        break;
      }
      out.append(body, eol + 2, eol + 2 + size);
      pos = eol + 2 + size + 2;
    }
    return out.toString();
  }
}
