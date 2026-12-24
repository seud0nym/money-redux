package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the app window's code and other files must agree on for one taskbar icon (issue #541). */
class TaskbarIdentityTest {

  private static String read(String first, String... more) throws IOException {
    return Files.readString(Path.of("..").resolve(Path.of(first, more)), StandardCharsets.UTF_8);
  }

  @Test
  void theInstallersShortcutsHaveTheWindowsAppId() throws IOException {
    String script = read("packaging", "windows", "build-installer.ps1");
    assertTrue(script.contains("$appId = \"" + AppWindow.APP_ID + "\""));
  }

  @Test
  void aPinMadeFromTheWindowOpensTheSameBook() {
    assertEquals("\"C:\\a b\\app.exe\"", AppWindow.commandLine("C:\\a b\\app.exe", List.of()));
    assertEquals(
        "\"C:\\app.exe\" \"--data-dir=D:\\my books\" \"--log-dir=E:\\\\\"",
        AppWindow.commandLine("C:\\app.exe", List.of("--data-dir=D:\\my books", "--log-dir=E:\\")));
  }

  @Test
  void theWindowIsFoundByTheTitleTheWebAppGivesIt() throws IOException {
    assertTrue(read("web", "index.html").contains("<title>" + AppWindow.TITLE + "</title>"));
    String texts = read("web", "src", "i18n", "en.json");
    assertTrue(texts.contains("\"name\": \"" + AppWindow.TITLE + "\","));
  }
}
