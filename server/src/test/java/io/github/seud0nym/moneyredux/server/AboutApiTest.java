package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class AboutApiTest {

  @Test
  void schemaVersionReadsFlywayHistoryThroughJooq() {
    try (Book book = Book.inMemory(Log.consoleOnly(System.err))) {
      assertTrue(BookHolder.of(book, null).schemaVersion() > 0);
    }
  }

  @Test
  void aboutReturnsBuildAndRuntimeFieldsWithoutPrivateLocationDetails() throws Exception {
    Config config =
        new Config(
            Mode.STANDALONE,
            "127.0.0.1",
            0,
            Path.of("canary-data-dir"),
            true,
            Path.of("canary-data-dir/logs"),
            Duration.ofSeconds(15));
    Guard guard = Guard.create(() -> {});
    WindowTracker windows = WindowTracker.counting();
    ByteArrayOutputStream logs = new ByteArrayOutputStream();
    Javalin app =
        SignedInServer.create(
            config,
            Log.consoleOnly(new PrintStream(logs, true, StandardCharsets.UTF_8)),
            windows,
            guard,
            null);
    try {
      app.start(config.host(), config.port());
      HttpResponse<String> response =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(
                          URI.create("http://127.0.0.1:" + app.port() + "/api/about"))
                      .header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token())
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(200, response.statusCode(), logs.toString(StandardCharsets.UTF_8));
      for (String field :
          new String[] {
            "version",
            "commit",
            "commitShort",
            "commitTime",
            "buildTime",
            "dirty",
            "mode",
            "schemaVersion",
            "sqliteVersion",
            "javaVersion"
          }) {
        assertTrue(response.body().contains("\"" + field + "\""), field);
      }
      assertTrue(response.body().contains("\"mode\":\"standalone\""));
      assertFalse(response.body().contains("canary-data-dir"));
      assertFalse(response.body().contains("hostname"));
      assertFalse(response.body().contains("file:"));
      assertFalse(response.body().contains("/"));
      assertFalse(response.body().contains("\\"));

      HttpResponse<String> openApi =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(
                          URI.create("http://127.0.0.1:" + app.port() + "/api/openapi.json"))
                      .header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token())
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(200, openApi.statusCode());
      JsonNode schemaVersion =
          new ObjectMapper()
              .readTree(openApi.body())
              .get("components")
              .get("schemas")
              .get("About")
              .get("properties")
              .get("schemaVersion");
      assertTrue(schemaVersion.get("type").isArray());
      assertEquals("integer", schemaVersion.get("type").get(0).asText());
      assertEquals("null", schemaVersion.get("type").get(1).asText());
    } finally {
      app.stop();
      windows.close();
    }
  }

  @Test
  void versionOptionPrintsBuildDetailsWithoutStartingServer() {
    PrintStream original = System.out;
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    try {
      System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
      Main.main(new String[] {"--version"});
    } finally {
      System.setOut(original);
    }
    String version = output.toString(StandardCharsets.UTF_8);
    assertTrue(version.startsWith("money-redux "));
    assertTrue(version.contains("("));
    assertTrue(version.contains(", "));
    assertFalse(version.contains("server.started"));
  }
}
