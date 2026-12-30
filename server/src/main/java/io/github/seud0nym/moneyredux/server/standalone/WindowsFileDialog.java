package io.github.seud0nym.moneyredux.server.standalone;

import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.HWND;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.INT;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.PTR;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.bind;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.call;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.callInt;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.callLong;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.guid;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.method;
import static io.github.seud0nym.moneyredux.server.standalone.WindowsDesktop.wide;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Windows' own dialog to open a file or pick a folder ({@code IFileOpenDialog}). It belongs to the
 * app's window, though that is another process's (Edge): so it opens in front of it and stays
 * there, and the window takes no input meanwhile. It needs only {@code java.base}.
 */
// Native calls are what this class is for; the jar's manifest allows them (Enable-Native-Access).
@SuppressWarnings("restricted")
final class WindowsFileDialog implements FileDialog {

  private static final UUID CLSID_FILE_OPEN_DIALOG =
      UUID.fromString("dc1c5a9c-e88a-4dde-a5a1-60f82a20aef7");
  private static final UUID IID_FILE_OPEN_DIALOG =
      UUID.fromString("d57c7288-d4ad-4768-be02-9d969532d960");
  private static final int CLSCTX_INPROC_SERVER = 1;

  // Slots in IFileOpenDialog's method table (shobjidl_core.h).
  private static final int SHOW = 3;
  private static final int SET_FILE_TYPES = 4;
  private static final int SET_OPTIONS = 9;
  private static final int GET_OPTIONS = 10;
  private static final int GET_RESULT = 20;

  /** {@code IShellItem::GetDisplayName}. */
  private static final int GET_DISPLAY_NAME = 5;

  private static final int SIGDN_FILESYSPATH = 0x80058000;

  private static final int FOS_NOCHANGEDIR = 0x8;
  private static final int FOS_PICKFOLDERS = 0x20;
  private static final int FOS_FORCEFILESYSTEM = 0x40;
  private static final int FOS_PATHMUSTEXIST = 0x800;
  private static final int FOS_FILEMUSTEXIST = 0x1000;

  /** The file's name is not to be in Windows' lists of recent files. */
  private static final int FOS_DONTADDTORECENT = 0x2000000;

  /** {@code HRESULT_FROM_WIN32(ERROR_CANCELLED)}. */
  private static final int CANCELLED = 0x800704C7;

  private static final int WM_CLOSE = 0x10;

  /** The class of a dialog's window. */
  private static final String DIALOG_CLASS = "#32770";

  private static final Duration DISMISS_WAIT = Duration.ofSeconds(2);

  private final LongSupplier owner;
  private final MethodHandle coInitializeEx;
  private final MethodHandle coUninitialize;
  private final MethodHandle coCreateInstance;
  private final MethodHandle coTaskMemFree;
  private final MethodHandle findWindowEx;
  private final MethodHandle getCurrentThreadId;
  private final MethodHandle getWindowThreadProcessId;
  private final MethodHandle postMessage;

  /** The Windows thread that shows the dialog now, 0 for none. */
  private volatile int asking;

  /**
   * @param owner gives the window the dialog is to belong to, or 0 for none
   */
  WindowsFileDialog(LongSupplier owner) {
    this.owner = owner;
    SymbolLookup user32 = SymbolLookup.libraryLookup("user32", Arena.global());
    SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
    SymbolLookup ole32 = SymbolLookup.libraryLookup("ole32", Arena.global());
    coInitializeEx = bind(ole32, "CoInitializeEx", INT, PTR, INT);
    coUninitialize = bindVoid(ole32, "CoUninitialize", FunctionDescriptor.ofVoid());
    coCreateInstance = bind(ole32, "CoCreateInstance", INT, PTR, PTR, INT, PTR, PTR);
    coTaskMemFree = bindVoid(ole32, "CoTaskMemFree", FunctionDescriptor.ofVoid(PTR));
    findWindowEx = bind(user32, "FindWindowExW", HWND, HWND, HWND, PTR, PTR);
    getCurrentThreadId = bind(kernel32, "GetCurrentThreadId", INT);
    getWindowThreadProcessId = bind(user32, "GetWindowThreadProcessId", INT, HWND, PTR);
    postMessage = bind(user32, "PostMessageW", INT, HWND, INT, HWND, HWND);
  }

  private static MethodHandle bindVoid(
      SymbolLookup library, String name, FunctionDescriptor descriptor) {
    return Linker.nativeLinker()
        .downcallHandle(
            library.find(name).orElseThrow(WindowsDesktop.DesktopException::new), descriptor);
  }

  /** To be called on a platform thread of its own: COM keeps state for each one. */
  @Override
  public Path ask(Kind kind) throws IOException {
    int initialised =
        callInt(coInitializeEx, MemorySegment.NULL, WindowsDesktop.COINIT_APARTMENTTHREADED);
    if (initialised < 0) {
      throw new IOException();
    }
    try (Arena arena = Arena.ofConfined()) {
      asking = callInt(getCurrentThreadId);
      MemorySegment out = arena.allocate(PTR);
      require(
          callInt(
              coCreateInstance,
              guid(arena, CLSID_FILE_OPEN_DIALOG),
              MemorySegment.NULL,
              CLSCTX_INPROC_SERVER,
              guid(arena, IID_FILE_OPEN_DIALOG),
              out));
      MemorySegment dialog = out.get(PTR, 0);
      try {
        return ask(arena, dialog, kind);
      } finally {
        release(dialog);
      }
    } catch (WindowsDesktop.DesktopException e) {
      throw new IOException();
    } finally {
      asking = 0;
      call(coUninitialize);
    }
  }

  private Path ask(Arena arena, MemorySegment dialog, Kind kind) throws IOException {
    MemorySegment options = arena.allocate(INT);
    require(callInt(method(dialog, GET_OPTIONS, PTR, PTR), dialog, options));
    int wanted =
        options.get(INT, 0)
            | FOS_NOCHANGEDIR
            | FOS_FORCEFILESYSTEM
            | FOS_PATHMUSTEXIST
            | FOS_DONTADDTORECENT
            | (kind == Kind.FOLDER ? FOS_PICKFOLDERS : FOS_FILEMUSTEXIST);
    require(callInt(method(dialog, SET_OPTIONS, PTR, INT), dialog, wanted));
    if (kind == Kind.BOOK) {
      // COMDLG_FILTERSPEC: a name and a pattern each. Patterns alone, so nothing to translate.
      String[] patterns = {BOOK_PATTERN, "*.*"};
      MemorySegment specs = arena.allocate(PTR, 2L * patterns.length);
      for (int i = 0; i < patterns.length; i++) {
        MemorySegment pattern = wide(arena, patterns[i]);
        specs.setAtIndex(PTR, 2L * i, pattern);
        specs.setAtIndex(PTR, 2L * i + 1, pattern);
      }
      require(
          callInt(method(dialog, SET_FILE_TYPES, PTR, INT, PTR), dialog, patterns.length, specs));
    }
    int shown = callInt(method(dialog, SHOW, PTR, HWND), dialog, owner.getAsLong());
    if (shown == CANCELLED) {
      return null;
    }
    require(shown);
    MemorySegment out = arena.allocate(PTR);
    require(callInt(method(dialog, GET_RESULT, PTR, PTR), dialog, out));
    MemorySegment item = out.get(PTR, 0);
    try {
      require(callInt(method(item, GET_DISPLAY_NAME, PTR, INT, PTR), item, SIGDN_FILESYSPATH, out));
      MemorySegment name = out.get(PTR, 0);
      try {
        return Path.of(name.reinterpret(Long.MAX_VALUE).getString(0, StandardCharsets.UTF_16LE));
      } catch (IllegalArgumentException e) {
        // No path to Java. The exception quotes it.
        throw new IOException();
      } finally {
        call(coTaskMemFree, name);
      }
    } finally {
      release(item);
    }
  }

  /**
   * A dialog that went with the process would leave the browser's window disabled for good, so it
   * is closed before that, and the dialog enables its owner again.
   */
  @Override
  public void dismiss() {
    long deadline = System.nanoTime() + DISMISS_WAIT.toNanos();
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment dialogClass = wide(arena, DIALOG_CLASS);
      while (asking != 0 && System.nanoTime() - deadline < 0) {
        long window = 0;
        do {
          window = callLong(findWindowEx, 0L, window, dialogClass, MemorySegment.NULL);
          if (window != 0
              && callInt(getWindowThreadProcessId, window, MemorySegment.NULL) == asking) {
            callInt(postMessage, window, WM_CLOSE, 0L, 0L);
          }
        } while (window != 0);
        Thread.sleep(50);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void release(MemorySegment object) {
    callInt(method(object, WindowsDesktop.RELEASE, PTR), object);
  }

  private static void require(int result) throws IOException {
    if (result < 0) {
      throw new IOException();
    }
  }
}
