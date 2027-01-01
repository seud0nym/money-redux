package io.github.seud0nym.moneyredux.server.standalone;

import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.INT;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.PTR;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.bind;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.callInt;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.wide;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.util.Optional;

/**
 * Finds a Windows account by its SID, which is the same in every display language. Java can only
 * look an account up by name, and does not show a principal's SID, so Windows is asked for the name
 * that goes with the SID on this computer.
 */
// Native calls are what this class is for; the jar's manifest allows them (Enable-Native-Access).
@SuppressWarnings("restricted")
final class WindowsAccounts {

  /** Characters: more than an account or domain name can have. */
  private static final int NAME_CHARS = 512;

  private WindowsAccounts() {}

  /** Empty if Windows knows no account for the SID, or cannot be asked. */
  static Optional<UserPrincipal> bySid(String sid, UserPrincipalLookupService accounts) {
    try (Arena arena = Arena.ofConfined()) {
      SymbolLookup advapi32 = SymbolLookup.libraryLookup("advapi32", Arena.global());
      SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
      MemorySegment converted = arena.allocate(PTR);
      if (callInt(
              bind(advapi32, "ConvertStringSidToSidW", INT, PTR, PTR), wide(arena, sid), converted)
          == 0) {
        return Optional.empty();
      }
      MemorySegment binary = converted.get(PTR, 0);
      MemorySegment name = arena.allocate(NAME_CHARS * 2L, 2);
      MemorySegment domain = arena.allocate(NAME_CHARS * 2L, 2);
      int found;
      try {
        found =
            callInt(
                bind(advapi32, "LookupAccountSidW", INT, PTR, PTR, PTR, PTR, PTR, PTR, PTR),
                MemorySegment.NULL,
                binary,
                name,
                arena.allocateFrom(INT, NAME_CHARS),
                domain,
                arena.allocateFrom(INT, NAME_CHARS),
                arena.allocate(INT));
      } finally {
        free(kernel32, binary);
      }
      if (found == 0) {
        return Optional.empty();
      }
      String account = name.getString(0, StandardCharsets.UTF_16LE);
      String owning = domain.getString(0, StandardCharsets.UTF_16LE);
      return Optional.of(
          accounts.lookupPrincipalByName(owning.isEmpty() ? account : owning + "\\" + account));
    } catch (IOException | RuntimeException | LinkageError e) {
      return Optional.empty();
    }
  }

  private static void free(SymbolLookup kernel32, MemorySegment memory) {
    WindowsDesktop.call(bind(kernel32, "LocalFree", PTR, PTR), memory);
  }
}
