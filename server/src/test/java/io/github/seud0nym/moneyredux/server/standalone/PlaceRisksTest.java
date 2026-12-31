package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Where a book had better not be kept (issue #617), as far as a folder tells. */
class PlaceRisksTest {

  @TempDir Path tmp;

  private static PlaceRisk of(Path folder) {
    return PlaceRisks.of(folder, Map.of(), _ -> false, _ -> false);
  }

  private Path folder(String... names) throws Exception {
    Path at = tmp;
    for (String name : names) {
      at = at.resolve(name);
    }
    return Files.createDirectories(at);
  }

  @Test
  void anOrdinaryFolderHasNoRisk() throws Exception {
    // Names that only begin or end like a service's.
    for (String name : new String[] {"Money", "Boxes", "OneDriver", "My Dropbox notes", "Drive"}) {
      assertNull(of(folder(name)), name);
    }
  }

  @Test
  void theFoldersOfCloudServicesAreKnownByName() throws Exception {
    for (String name :
        new String[] {
          "OneDrive",
          "OneDrive - Contoso",
          "Dropbox (Personal)",
          "Google Drive",
          "GoogleDrive-someone",
          "My Drive",
          "iCloudDrive",
          "Mobile Documents",
          "Box",
          "ownCloud",
          "pCloud Drive"
        }) {
      assertEquals(PlaceRisk.SYNCED, of(folder(name, "Money")), name);
    }
  }

  @Test
  void aSyncedFolderIsKnownByWhatTheServiceKeepsInIt() throws Exception {
    Path synced = folder("Shared");
    Files.createFile(synced.resolve(".stfolder"));

    assertEquals(PlaceRisk.SYNCED, of(folder("Shared", "Money")));
  }

  @Test
  void oneDriveIsKnownByTheSettingWindowsHasForIt() throws Exception {
    Path cloud = folder("Cloud");
    Map<String, String> env = Map.of("OneDriveCommercial", cloud.toString());

    assertEquals(
        PlaceRisk.SYNCED, PlaceRisks.of(folder("Cloud", "Money"), env, _ -> false, _ -> false));
    assertNull(PlaceRisks.of(folder("Money"), env, _ -> false, _ -> false));
    assertNull(PlaceRisks.of(folder("Money"), Map.of("OneDrive", ""), _ -> false, _ -> false));
  }

  @Test
  void whatTheSystemSaysCounts() throws Exception {
    Path folder = folder("Money");

    assertEquals(PlaceRisk.SYNCED, PlaceRisks.of(folder, Map.of(), _ -> false, _ -> true));
    assertEquals(PlaceRisk.NETWORK, PlaceRisks.of(folder, Map.of(), _ -> true, _ -> true));
  }

  @Test
  void aLinkIsFollowed() throws Exception {
    Path cloud = folder("Dropbox", "Money");
    Path link = tmp.resolve("link");
    try {
      Files.createSymbolicLink(link, cloud);
    } catch (Exception e) {
      // Windows, without the right to.
      return;
    }

    assertEquals(PlaceRisk.SYNCED, of(link));
  }

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void windowsAnswersForAFolder() throws Exception {
    assertFalse(WindowsPlaces.isRemote(tmp));
    assertFalse(WindowsPlaces.isSyncRoot(tmp));
    assertNull(PlaceRisks.of(tmp));
  }

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void windowsHasAllThatTheDialogCalls() {
    WindowsFileDialog dialog = new WindowsFileDialog(() -> 0L);
    // None is open.
    assertDoesNotThrow(dialog::dismiss);
  }
}
