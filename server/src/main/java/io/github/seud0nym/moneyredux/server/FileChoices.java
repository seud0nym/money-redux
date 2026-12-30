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
import java.util.Map;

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

  private final FileDialog dialog;
  private final Log log;

  // Guarded by this.
  private Choice last;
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
    // A platform thread: the dialog is the system's, and holds on to the thread that shows it.
    Thread.ofPlatform().daemon().name("file-dialog").start(() -> answer(asked));
    return asked.view();
  }

  private void answer(Choice asked) {
    FileChoiceState state = FileChoiceState.FAILED;
    Path path = null;
    PlaceRisk risk = null;
    try {
      path = dialog.ask(asked.kind());
      if (path == null) {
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
        last = new Choice(asked.id(), asked.kind(), state, path, risk);
      }
    }
  }

  private boolean isAsking() {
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
      if (known(id).state() != FileChoiceState.ASKING) {
        return;
      }
    }
    dialog.dismiss();
  }

  private Choice known(String id) {
    if (last == null || !last.id().equals(id)) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    return last;
  }

  /**
   * The path chosen, which stays chosen: a request that is refused can be made again.
   *
   * @throws ApiException 409 {@code FILE_CHOICE_GONE} if this is not the last choice, was used, is
   *     of another kind, or nothing is chosen
   */
  synchronized Path path(String id, FileDialog.Kind kind) {
    if (last == null
        || !last.id().equals(id)
        || last.kind() != kind
        || last.state() != FileChoiceState.CHOSEN) {
      throw new ApiException(409, ErrorCode.FILE_CHOICE_GONE, Map.of());
    }
    return last.path();
  }

  /** It was used, and is not to be used again. */
  synchronized void used(String id) {
    if (last != null && last.id().equals(id)) {
      last = null;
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
    }
    dialog.dismiss();
  }
}
