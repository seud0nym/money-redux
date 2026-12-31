package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.github.seud0nym.moneyredux.server.standalone.FileDialog;
import io.github.seud0nym.moneyredux.server.standalone.PlaceRisk;
import io.github.seud0nym.moneyredux.server.standalone.PlaceRisks;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.function.Function;

/**
 * Standalone: what the user chooses in the system's file dialog, one at a time. A page is told what
 * became of the dialog, and the folder, to show it; the path stays here, and the page's next
 * request names the choice. So no request can have the app open a path that the user did not choose
 * in the dialog.
 *
 * <p>The dialog may stay open for as long as the user likes, longer than a request may take: it has
 * a thread of its own, and the page asks again until there is an answer.
 */
final class FileChoices implements AutoCloseable {

  /** The one before is forgotten when another is asked for. */
  private record Choice(
      String id, FileDialog.Kind kind, FileChoiceState state, Path path, PlaceRisk risk) {
    FileChoice view() {
      Path folder = path == null || kind == FileDialog.Kind.FOLDER ? path : path.getParent();
      return new FileChoice(id, state, folder == null ? null : folder.toString(), risk);
    }

    @Override
    public String toString() {
      return "Choice[]"; // As FileChoice.
    }
  }

  private static final Duration DISMISS_PAUSE = Duration.ofMillis(50);
  private static final Duration DISMISS_WAIT = Duration.ofSeconds(3);

  private final FileDialog dialog;
  private final Log log;

  // Guarded by this.
  private Choice last;

  /** The choice that a request is using, which no other may then use. */
  private Choice inUse;

  /** The last one, while its dialog is shown or on its way, is no longer wanted. */
  private boolean dismissed;

  private boolean stopped;

  FileChoices(FileDialog dialog, Log log) {
    this.dialog = dialog;
    this.log = log;
  }

  /**
   * Shows the dialog, and returns at once.
   *
   * @throws ApiException 409 {@code FILE_DIALOG_OPEN}, or 503 {@code SHUTTING_DOWN}
   */
  synchronized FileChoice ask(FileDialog.Kind kind) {
    if (stopped) {
      throw new ApiException(503, ErrorCode.SHUTTING_DOWN, Map.of());
    }
    if (isAsking()) {
      throw new ApiException(409, ErrorCode.FILE_DIALOG_OPEN, Map.of());
    }
    Choice asked = new Choice(Uid.next(), kind, FileChoiceState.ASKING, null, null);
    last = asked;
    dismissed = false;
    // A platform thread: the dialog is the system's, and holds on to the thread that shows it.
    Thread.ofPlatform().daemon().name("file-dialog").start(() -> answer(asked));
    return asked.view();
  }

  private void answer(Choice asked) {
    FileChoiceState state = FileChoiceState.FAILED;
    Path path = null;
    PlaceRisk risk = null;
    try {
      path = isDismissed() ? null : dialog.ask(asked.kind());
      if (path == null || isDismissed()) {
        path = null;
        state = FileChoiceState.CANCELLED;
      } else {
        path = path.toAbsolutePath();
        Path folder = asked.kind() == FileDialog.Kind.FOLDER ? path : path.getParent();
        risk = PlaceRisks.of(folder);
        state = FileChoiceState.CHOSEN;
      }
    } catch (IOException | RuntimeException | LinkageError e) {
      path = null;
      log.event(Code.FILE_DIALOG_FAILED).with(Field.EXCEPTION, e).emit();
    } finally {
      // Also after another error, which ends this thread: else no dialog could be shown again.
      synchronized (this) {
        if (dismissed && state == FileChoiceState.CHOSEN) {
          // Since it was looked at above.
          state = FileChoiceState.CANCELLED;
          path = null;
          risk = null;
        }
        last = new Choice(asked.id(), asked.kind(), state, path, risk);
      }
    }
  }

  private synchronized boolean isDismissed() {
    return dismissed;
  }

  private synchronized boolean isAsking() {
    return last != null && last.state() == FileChoiceState.ASKING;
  }

  /**
   * @throws ApiException 404 {@code NOT_FOUND}: it is not the last one, or was used
   */
  synchronized FileChoice view(String id) {
    return known(id).view();
  }

  /**
   * Closes the dialog, if it is still open, as if the user had cancelled it.
   *
   * @throws ApiException as {@link #view}
   */
  void cancel(String id) {
    synchronized (this) {
      if (known(id).state() != FileChoiceState.ASKING || dismissed) {
        return;
      }
      dismissed = true;
    }
    dismiss();
  }

  /**
   * Closes the dialog, and waits a little for it to be gone. It may only be on its way, with no
   * window yet to close: so this is tried until there is an answer, however long that takes.
   */
  private void dismiss() {
    Thread closing =
        Thread.ofPlatform()
            .daemon()
            .name("file-dialog-close")
            .start(
                () -> {
                  try {
                    while (dismissed()) {
                      Thread.sleep(DISMISS_PAUSE);
                    }
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                });
    try {
      closing.join(DISMISS_WAIT);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Closes the dialog if it is still to be closed. As one step: no other dialog can be asked for
   * between the look and the closing, and be the one that is closed.
   *
   * @return false once there is none to close
   */
  private synchronized boolean dismissed() {
    if (!dismissed || !isAsking()) {
      return false;
    }
    dialog.dismiss();
    return true;
  }

  private Choice known(String id) {
    if (last == null || !last.id().equals(id)) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    return last;
  }

  /**
   * Does this with the path chosen, once: if it fails, as a request that is refused, the path stays
   * chosen, and the request can be made again.
   *
   * @throws ApiException 409 {@code FILE_CHOICE_GONE} if this is not the last choice, was used or
   *     is being used, is of another kind, or nothing is chosen
   */
  <T> T use(String id, FileDialog.Kind kind, Function<Path, T> action) {
    Choice taken;
    synchronized (this) {
      if (last == null
          || last == inUse
          || !last.id().equals(id)
          || last.kind() != kind
          || last.state() != FileChoiceState.CHOSEN) {
        throw new ApiException(409, ErrorCode.FILE_CHOICE_GONE, Map.of());
      }
      taken = last;
      inUse = taken;
    }
    boolean used = false;
    try {
      T result = action.apply(taken.path());
      used = true;
      return result;
    } finally {
      synchronized (this) {
        if (inUse == taken) {
          inUse = null;
        }
        if (used && last == taken) {
          last = null;
        }
      }
    }
  }

  /** Closes a dialog that is open; none is shown any more. */
  @Override
  public void close() {
    synchronized (this) {
      stopped = true;
      if (!isAsking()) {
        return;
      }
      dismissed = true;
    }
    dismiss();
  }
}
