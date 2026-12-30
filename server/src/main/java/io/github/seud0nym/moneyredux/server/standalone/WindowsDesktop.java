package io.github.seud0nym.moneyredux.server.standalone;

import java.lang.foreign.AddressLayout;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The few Windows API calls the app window needs: finding the open windows of our Edge profile,
 * bringing one forward, and giving them the app's taskbar identity (server/README.md, Standalone
 * lifecycle). Only made on Windows. Window titles are compared by Windows, never read, and nothing
 * here is logged; an exception carries no message.
 */
// Native calls are what this class is for; the jar's manifest allows them (Enable-Native-Access).
@SuppressWarnings("restricted")
final class WindowsDesktop {

  /**
   * How the taskbar sees a window.
   *
   * @param appId the AppUserModelID: windows and pinned shortcuts with the same one share an icon
   * @param command the command line that a pin made from the window starts
   * @param icon that pin's icon, as {@code <file>,<index>}
   * @param name the name of such a pin
   */
  record Identity(String appId, String command, String icon, String name) {}

  /** A Windows call that failed. Carries no message. */
  static final class DesktopException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    DesktopException() {
      super(null, null, false, false);
    }
  }

  /** The class of every Chromium top-level window (ui/gfx/win/window_impl.cc). */
  private static final String BROWSER_WINDOW_CLASS = "Chrome_WidgetWin_1";

  /**
   * Chromium's one-process-per-profile check (chrome/browser/process_singleton_win.cc): the browser
   * process of a profile holds a message-only window of this class, titled with the profile folder.
   */
  private static final String PROFILE_WINDOW_CLASS = "Chrome_MessageWindow";

  private static final long HWND_MESSAGE = -3;
  private static final int GW_OWNER = 4;
  private static final int GA_ROOTOWNER = 3;
  private static final int SW_RESTORE = 9;
  static final int COINIT_APARTMENTTHREADED = 2;
  private static final short VT_LPWSTR = 31;

  /** {@code INPUT} on 64-bit Windows; all zeros is a mouse event that moves and presses nothing. */
  private static final int INPUT_SIZE = 40;

  /** {@code PROPVARIANT} on 64-bit Windows: the type at 0, the value at 8. */
  private static final int PROPVARIANT_SIZE = 24;

  private static final int PROPVARIANT_VALUE = 8;

  // Slots in IPropertyStore's method table; the first three are every COM object's.
  static final int RELEASE = 2;
  private static final int GET_VALUE = 5;
  private static final int SET_VALUE = 6;

  private static final UUID IID_PROPERTY_STORE =
      UUID.fromString("886d8eeb-8cf2-4446-8d02-cdba1dbdcf99");

  /** The {@code System.AppUserModel.*} properties (propkey.h). */
  private static final UUID APP_USER_MODEL =
      UUID.fromString("9f4c2855-9f79-4b39-a8d0-e1d42de1d5f3");

  private static final int RELAUNCH_COMMAND = 2;
  private static final int RELAUNCH_ICON = 3;
  private static final int RELAUNCH_NAME = 4;
  private static final int APP_ID = 5;

  /** Bounds the walk over the top-level windows, whose order can change under it. */
  private static final int MAX_WINDOWS = 200;

  private static final Duration FOREGROUND_WAIT = Duration.ofSeconds(1);
  private static final long POLL_MILLIS = 20;

  static final AddressLayout PTR = ValueLayout.ADDRESS;
  // A window handle is as wide as a pointer and is only ever passed back to Windows.
  static final ValueLayout.OfLong HWND = ValueLayout.JAVA_LONG;
  static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT;

  private final MethodHandle findWindowEx;
  private final MethodHandle getWindowThreadProcessId;
  private final MethodHandle isWindowVisible;
  private final MethodHandle getWindow;
  private final MethodHandle isIconic;
  private final MethodHandle isHungAppWindow;
  private final MethodHandle showWindowAsync;
  private final MethodHandle setForegroundWindow;
  private final MethodHandle getForegroundWindow;
  private final MethodHandle getLastActivePopup;
  private final MethodHandle getAncestor;
  private final MethodHandle sendInput;
  private final MethodHandle shGetPropertyStoreForWindow;
  private final MethodHandle coInitializeEx;
  private final MethodHandle coUninitialize;
  private final MethodHandle propVariantClear;

  WindowsDesktop() {
    SymbolLookup user32 = SymbolLookup.libraryLookup("user32", Arena.global());
    SymbolLookup shell32 = SymbolLookup.libraryLookup("shell32", Arena.global());
    SymbolLookup ole32 = SymbolLookup.libraryLookup("ole32", Arena.global());
    findWindowEx = bind(user32, "FindWindowExW", HWND, HWND, HWND, PTR, PTR);
    getWindowThreadProcessId = bind(user32, "GetWindowThreadProcessId", INT, HWND, PTR);
    isWindowVisible = bind(user32, "IsWindowVisible", INT, HWND);
    getWindow = bind(user32, "GetWindow", HWND, HWND, INT);
    isIconic = bind(user32, "IsIconic", INT, HWND);
    isHungAppWindow = bind(user32, "IsHungAppWindow", INT, HWND);
    showWindowAsync = bind(user32, "ShowWindowAsync", INT, HWND, INT);
    setForegroundWindow = bind(user32, "SetForegroundWindow", INT, HWND);
    getForegroundWindow = bind(user32, "GetForegroundWindow", HWND);
    getLastActivePopup = bind(user32, "GetLastActivePopup", HWND, HWND);
    getAncestor = bind(user32, "GetAncestor", HWND, HWND, INT);
    sendInput = bind(user32, "SendInput", INT, INT, PTR, INT);
    shGetPropertyStoreForWindow = bind(shell32, "SHGetPropertyStoreForWindow", INT, HWND, PTR, PTR);
    coInitializeEx = bind(ole32, "CoInitializeEx", INT, PTR, INT);
    coUninitialize =
        Linker.nativeLinker()
            .downcallHandle(
                ole32.find("CoUninitialize").orElseThrow(DesktopException::new),
                FunctionDescriptor.ofVoid());
    propVariantClear = bind(ole32, "PropVariantClear", INT, PTR);
  }

  static MethodHandle bind(
      SymbolLookup library, String name, MemoryLayout result, MemoryLayout... args) {
    return Linker.nativeLinker()
        .downcallHandle(
            library.find(name).orElseThrow(DesktopException::new),
            FunctionDescriptor.of(result, args));
  }

  /**
   * Brings the topmost window titled {@code title} of the browser running on {@code profile}
   * forward, restored if it was minimised.
   *
   * @return false if there is none, it does not respond, or Windows would not let it come forward
   */
  boolean bringForward(Path profile, String title) {
    List<Long> windows = windows(profile, title);
    if (windows.isEmpty()) {
      return false;
    }
    long window = windows.get(0);
    if (isTrue(isHungAppWindow, window)) {
      return false;
    }
    if (isTrue(isIconic, window)) {
      callInt(showWindowAsync, window, SW_RESTORE);
    }
    if (activate(window)) {
      return true;
    }
    // Windows lets only some processes choose the foreground window; one is the process that made
    // the last input. An empty mouse event makes this that process.
    try (Arena arena = Arena.ofConfined()) {
      callInt(sendInput, 1, arena.allocate(INPUT_SIZE, 8), INPUT_SIZE);
    }
    return activate(window);
  }

  /**
   * The topmost window titled {@code title} of the browser running on {@code profile}, for a dialog
   * to belong to; 0 if there is none.
   */
  long topmost(Path profile, String title) {
    List<Long> windows = windows(profile, title);
    return windows.isEmpty() ? 0 : windows.get(0);
  }

  /** Asks for the foreground and waits until the window has it and is not minimised. */
  private boolean activate(long window) {
    // A window with a dialog open, such as a file picker, takes no input itself: the dialog does.
    callInt(setForegroundWindow, callLong(getLastActivePopup, window));
    long deadline = System.nanoTime() + FOREGROUND_WAIT.toNanos();
    while (true) {
      long front = callLong(getForegroundWindow);
      if (front != 0
          && callLong(getAncestor, front, GA_ROOTOWNER) == window
          && !isTrue(isIconic, window)) {
        return true;
      }
      if (System.nanoTime() - deadline > 0) {
        return false;
      }
      try {
        Thread.sleep(POLL_MILLIS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
  }

  /**
   * Gives every open window of the browser running on {@code profile} the taskbar identity, where
   * it does not have it yet.
   *
   * @return how many windows were changed
   */
  int label(Path profile, Identity identity) {
    List<Long> windows = windows(profile, null);
    if (windows.isEmpty()) {
      return 0;
    }
    // Fails only if the thread already uses COM in another mode, which serves as well.
    boolean initialised =
        callInt(coInitializeEx, MemorySegment.NULL, COINIT_APARTMENTTHREADED) >= 0;
    try {
      int changed = 0;
      for (long window : windows) {
        if (label(window, identity)) {
          changed++;
        }
      }
      return changed;
    } finally {
      if (initialised) {
        call(coUninitialize);
      }
    }
  }

  private boolean label(long window, Identity identity) {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment out = arena.allocate(PTR);
      if (callInt(shGetPropertyStoreForWindow, window, guid(arena, IID_PROPERTY_STORE), out) < 0) {
        // Closed since it was found.
        return false;
      }
      MemorySegment store = out.get(PTR, 0);
      try {
        if (identity.appId().equals(get(arena, store, APP_ID))) {
          return false;
        }
        // The taskbar looks at the window again when the id is set, so the id goes last.
        set(arena, store, RELAUNCH_COMMAND, identity.command());
        set(arena, store, RELAUNCH_NAME, identity.name());
        set(arena, store, RELAUNCH_ICON, identity.icon());
        set(arena, store, APP_ID, identity.appId());
        return true;
      } finally {
        callInt(method(store, RELEASE, PTR), store);
      }
    }
  }

  private String get(Arena arena, MemorySegment store, int property) {
    MemorySegment value = arena.allocate(PROPVARIANT_SIZE, 8);
    if (callInt(method(store, GET_VALUE, PTR, PTR, PTR), store, key(arena, property), value) < 0) {
      return null;
    }
    try {
      if (value.get(ValueLayout.JAVA_SHORT, 0) != VT_LPWSTR) {
        return null;
      }
      return value
          .get(PTR, PROPVARIANT_VALUE)
          .reinterpret(Long.MAX_VALUE)
          .getString(0, StandardCharsets.UTF_16LE);
    } finally {
      callInt(propVariantClear, value);
    }
  }

  private void set(Arena arena, MemorySegment store, int property, String text) {
    MemorySegment value = arena.allocate(PROPVARIANT_SIZE, 8);
    value.set(ValueLayout.JAVA_SHORT, 0, VT_LPWSTR);
    value.set(PTR, PROPVARIANT_VALUE, wide(arena, text));
    // The store copies the value.
    if (callInt(method(store, SET_VALUE, PTR, PTR, PTR), store, key(arena, property), value) < 0) {
      throw new DesktopException();
    }
  }

  /** A method of a COM object, by its slot in the method table. */
  static MethodHandle method(MemorySegment object, int slot, MemoryLayout... args) {
    MemorySegment table =
        object.reinterpret(PTR.byteSize()).get(PTR, 0).reinterpret(PTR.byteSize() * (slot + 1));
    return Linker.nativeLinker()
        .downcallHandle(table.getAtIndex(PTR, slot), FunctionDescriptor.of(INT, args));
  }

  /**
   * The visible top-level windows of the browser running on {@code profile}, topmost first; none if
   * it is not running. Windows of any other browser or profile are never among them.
   *
   * @param title only windows with this title, or null for all
   */
  private List<Long> windows(Path profile, String title) {
    List<Long> found = new ArrayList<>();
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment profileName = wide(arena, profile.toAbsolutePath().normalize().toString());
      long holder =
          callLong(findWindowEx, HWND_MESSAGE, 0L, wide(arena, PROFILE_WINDOW_CLASS), profileName);
      if (holder == 0) {
        return found;
      }
      int browser = processOf(arena, holder);
      MemorySegment windowClass = wide(arena, BROWSER_WINDOW_CLASS);
      MemorySegment wanted = title == null ? MemorySegment.NULL : wide(arena, title);
      long window = 0;
      for (int i = 0; i < MAX_WINDOWS; i++) {
        window = callLong(findWindowEx, 0L, window, windowClass, wanted);
        if (window == 0) {
          break;
        }
        if (processOf(arena, window) == browser
            && isTrue(isWindowVisible, window)
            && callLong(getWindow, window, GW_OWNER) == 0
            && !found.contains(window)) {
          found.add(window);
        }
      }
    }
    return found;
  }

  private int processOf(Arena arena, long window) {
    MemorySegment pid = arena.allocate(INT);
    callInt(getWindowThreadProcessId, window, pid);
    return pid.get(INT, 0);
  }

  static MemorySegment wide(Arena arena, String text) {
    return arena.allocateFrom(text, StandardCharsets.UTF_16LE);
  }

  private static MemorySegment key(Arena arena, int property) {
    MemorySegment key = arena.allocate(20, 4);
    MemorySegment.copy(guid(arena, APP_USER_MODEL), 0, key, 0, 16);
    key.set(INT, 16, property);
    return key;
  }

  /** A {@code GUID}: its first three fields are little-endian, the last eight bytes in order. */
  static MemorySegment guid(Arena arena, UUID id) {
    MemorySegment guid = arena.allocate(16, 4);
    long high = id.getMostSignificantBits();
    guid.set(INT, 0, (int) (high >>> 32));
    guid.set(ValueLayout.JAVA_SHORT, 4, (short) (high >>> 16));
    guid.set(ValueLayout.JAVA_SHORT, 6, (short) high);
    long low = id.getLeastSignificantBits();
    for (int i = 0; i < 8; i++) {
      guid.set(ValueLayout.JAVA_BYTE, 8 + i, (byte) (low >>> (56 - 8 * i)));
    }
    return guid;
  }

  private static boolean isTrue(MethodHandle function, long window) {
    return callInt(function, window) != 0;
  }

  static int callInt(MethodHandle function, Object... args) {
    return (int) call(function, args);
  }

  static long callLong(MethodHandle function, Object... args) {
    return (long) call(function, args);
  }

  static Object call(MethodHandle function, Object... args) {
    try {
      return function.invokeWithArguments(args);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      // A native call throws no checked exception.
      throw new DesktopException();
    }
  }
}
