package io.github.seud0nym.moneyredux.server.standalone;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.awt.AWTError;
import java.awt.GraphicsEnvironment;
import java.lang.reflect.InvocationTargetException;
import java.util.ResourceBundle;
import java.util.function.BooleanSupplier;
import javax.swing.JDialog;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;

/**
 * Tells the user why a standalone launch stopped, in a small window: started from an icon there is
 * no console to read the log line in (docs/architecture.md, Standalone window). Nothing is shown
 * with {@code open-window=false} or without a screen. The text comes from the reason alone.
 */
public final class FailureNotice {

  static final String BUNDLE = "messages.standalone";

  /** Shows a message and returns once the user has closed it. */
  interface Screen {
    void show(String title, String message) throws InterruptedException, InvocationTargetException;
  }

  private FailureNotice() {}

  /** Returns once the user has closed the window, or at once if none is shown. */
  public static void show(boolean openWindow, StandaloneException.Reason reason, Log log) {
    show(
        openWindow,
        reason,
        log,
        System.getProperty("os.name"),
        GraphicsEnvironment::isHeadless,
        FailureNotice::swing);
  }

  static void show(
      boolean openWindow,
      StandaloneException.Reason reason,
      Log log,
      String osName,
      BooleanSupplier headless,
      Screen screen) {
    if (!openWindow) {
      return;
    }
    try {
      if (headless.getAsBoolean()) {
        return;
      }
      ResourceBundle text = ResourceBundle.getBundle(BUNDLE);
      screen.show(text.getString("title"), text.getString(key(reason, osName)));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (InvocationTargetException | RuntimeException | LinkageError | AWTError e) {
      // Such as a screen that cannot be reached. The launch has already logged why it failed.
      log.event(Code.FAILURE_NOTICE_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  /** The message for a reason; without a browser it names the one this system uses. */
  static String key(StandaloneException.Reason reason, String osName) {
    if (reason != StandaloneException.Reason.NO_BROWSER) {
      return "failed";
    }
    return AppWindow.browserFor(osName) == AppWindow.Browser.EDGE
        ? "noBrowser.edge"
        : "noBrowser.chrome";
  }

  private static void swing(String title, String message)
      throws InterruptedException, InvocationTargetException {
    SwingUtilities.invokeAndWait(
        () -> {
          try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
          } catch (ReflectiveOperationException | javax.swing.UnsupportedLookAndFeelException e) {
            // Java's own look then.
          }
          JDialog dialog = new JOptionPane(message, JOptionPane.ERROR_MESSAGE).createDialog(title);
          dialog.setAlwaysOnTop(true);
          try {
            dialog.setVisible(true);
          } finally {
            dialog.dispose();
          }
        });
  }
}
