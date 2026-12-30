package io.github.seud0nym.moneyredux.server.standalone;

import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.INT;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.PTR;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.bind;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.callInt;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.wide;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Path;

/** What Windows says of a folder. False if it cannot be asked. */
@SuppressWarnings("restricted")
final class WindowsPlaces {

  private static final int DRIVE_REMOTE = 4;

  /** {@code CF_SYNC_ROOT_INFO_BASIC}, which gives a file id of 8 bytes. */
  private static final int SYNC_ROOT_INFO_BASIC = 0;

  private static final int SYNC_ROOT_INFO_SIZE = 8;

  private WindowsPlaces() {}

  /** Whether it is on a mapped network drive. */
  static boolean isRemote(Path folder) {
    if (folder.getRoot() == null) {
      return false;
    }
    try (Arena arena = Arena.ofConfined()) {
      SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
      return callInt(
              bind(kernel32, "GetDriveTypeW", INT, PTR), wide(arena, folder.getRoot().toString()))
          == DRIVE_REMOTE;
    } catch (RuntimeException | LinkageError e) {
      return false;
    }
  }

  /**
   * Whether a cloud service has told Windows that it syncs the folder (the Cloud Files API, which
   * OneDrive, iCloud Drive and others use). Windows before 10 does not have it.
   */
  static boolean isSyncRoot(Path folder) {
    try (Arena arena = Arena.ofConfined()) {
      SymbolLookup cldapi = SymbolLookup.libraryLookup("cldapi", Arena.global());
      MemorySegment info = arena.allocate(SYNC_ROOT_INFO_SIZE, 8);
      return callInt(
              bind(cldapi, "CfGetSyncRootInfoByPath", INT, PTR, INT, PTR, INT, PTR),
              wide(arena, folder.toString()),
              SYNC_ROOT_INFO_BASIC,
              info,
              SYNC_ROOT_INFO_SIZE,
              arena.allocate(INT))
          >= 0;
    } catch (RuntimeException | LinkageError e) {
      return false;
    }
  }
}
