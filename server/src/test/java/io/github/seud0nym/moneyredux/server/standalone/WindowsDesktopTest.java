package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Windows calls link and find nothing for a profile no browser runs on. What they do to a real
 * Edge window is checked on the installed app (.github/scripts/smoke-installer.ps1).
 */
@EnabledOnOs(OS.WINDOWS)
class WindowsDesktopTest {

  @TempDir Path profile;

  @Test
  void aProfileWithNoBrowserHasNoWindowToBringForwardOrLabel() {
    WindowsDesktop desktop = new WindowsDesktop();
    assertFalse(desktop.bringForward(profile, AppWindow.TITLE));
    assertEquals(
        0,
        desktop.label(
            profile,
            new WindowsDesktop.Identity(
                AppWindow.APP_ID, profile.resolve("app.exe"), AppWindow.TITLE)));
  }
}
