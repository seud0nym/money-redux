package io.github.seud0nym.moneyredux.server.standalone;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Test helper: raw HTTP over a socket, because the JDK client will not let a test set Host. */
final class RawHttp {

  record Response(int status, List<String[]> headers, String body) {
    String header(String name) {
      for (String[] h : headers) {
        if (h[0].equalsIgnoreCase(name)) {
          return h[1];
        }
      }
      return null;
    }

    List<String> headerValues(String name) {
      List<String> out = new ArrayList<>();
      for (String[] h : headers) {
        if (h[0].equalsIgnoreCase(name)) {
          out.add(h[1]);
        }
      }
      return out;
    }

    String compactBody() {
      return body.replaceAll("\\s", "");
    }
  }

  private RawHttp() {}

  /**
   * @param host the Host header value, or null to send none (then HTTP/1.0 is used)
   * @param cookie the Cookie header value, or null
   * @param headers extra headers as name, value pairs; with an Upgrade header the connection is
   *     offered for upgrade, else it closes after the response
   */
  static Response send(
      int port, String method, String path, String host, String cookie, String... headers)
      throws IOException {
    StringBuilder req = new StringBuilder();
    req.append(method).append(' ').append(path).append(host == null ? " HTTP/1.0" : " HTTP/1.1");
    req.append("\r\n");
    if (host != null) {
      req.append("Host: ").append(host).append("\r\n");
    }
    if (cookie != null) {
      req.append("Cookie: ").append(cookie).append("\r\n");
    }
    if (method.equals("POST")) {
      req.append("Content-Length: 0\r\n");
    }
    boolean upgrade = false;
    for (int i = 0; i + 1 < headers.length; i += 2) {
      req.append(headers[i]).append(": ").append(headers[i + 1]).append("\r\n");
      upgrade |= headers[i].equalsIgnoreCase("Upgrade");
    }
    req.append(upgrade ? "Connection: Upgrade, close\r\n\r\n" : "Connection: close\r\n\r\n");
    try (Socket s = new Socket()) {
      s.connect(new InetSocketAddress("127.0.0.1", port), 3000);
      s.setSoTimeout(5000);
      s.getOutputStream().write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
      s.getOutputStream().flush();
      ByteArrayOutputStream all = new ByteArrayOutputStream();
      s.getInputStream().transferTo(all);
      return parse(all.toString(StandardCharsets.UTF_8));
    }
  }

  private static Response parse(String raw) {
    int split = raw.indexOf("\r\n\r\n");
    String head = split < 0 ? raw : raw.substring(0, split);
    String body = split < 0 ? "" : raw.substring(split + 4);
    String[] lines = head.split("\r\n");
    int status = Integer.parseInt(lines[0].split(" ")[1]);
    List<String[]> headers = new ArrayList<>();
    for (int i = 1; i < lines.length; i++) {
      int colon = lines[i].indexOf(':');
      if (colon > 0) {
        headers.add(
            new String[] {
              lines[i].substring(0, colon).trim(), lines[i].substring(colon + 1).trim()
            });
      }
    }
    boolean chunked = false;
    for (String[] h : headers) {
      if (h[0].toLowerCase(Locale.ROOT).equals("transfer-encoding")
          && h[1].toLowerCase(Locale.ROOT).contains("chunked")) {
        chunked = true;
      }
    }
    return new Response(status, headers, chunked ? dechunk(body) : body);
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
