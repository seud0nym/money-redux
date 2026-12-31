package io.github.seud0nym.moneyredux.server.standalone;

import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import javax.swing.filechooser.FileNameExtensionFilter;

/**
 * Java's own dialog in the system's look, for Linux and macOS, on top of the other windows. It
 * needs the module {@code java.desktop} and a screen: without either there is no dialog.
 */
final class SwingFileDialog implements FileDialog {

  private volatile JDialog shown;

  @Override
  public Path ask(Kind kind) throws IOException {
    Path[] chosen = new Path[1];
    try {
      if (GraphicsEnvironment.isHeadless()) {
        throw new IOException();
      }
      SwingUtilities.invokeAndWait(() -> chosen[0] = show(kind));
    } catch (InvocationTargetException | LinkageError e) {
      // Such as a screen that is not there, or a Java without its graphics. No message, no path.
      throw new IOException();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException();
    }
    return chosen[0];
  }

  private Path show(Kind kind) {
    try {
      UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
    } catch (ReflectiveOperationException | javax.swing.UnsupportedLookAndFeelException e) {
      // Java's own look then.
    }
    Path[] approved = new Path[1];
    JFileChooser chooser =
        new JFileChooser() {
          private static final long serialVersionUID = 1L;

          @Override
          protected JDialog createDialog(java.awt.Component parent) {
            JDialog dialog = super.createDialog(parent);
            dialog.setAlwaysOnTop(true);
            shown = dialog;
            return dialog;
          }
        };
    if (kind == Kind.FOLDER) {
      chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
    } else {
      chooser.setFileFilter(new FileNameExtensionFilter(BOOK_PATTERN, "sqlite"));
    }
    try {
      if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
        approved[0] = chooser.getSelectedFile().toPath().toAbsolutePath();
      }
    } finally {
      shown = null;
    }
    return approved[0];
  }

  @Override
  public void dismiss() {
    JDialog dialog = shown;
    if (dialog != null) {
      SwingUtilities.invokeLater(dialog::dispose);
    }
  }
}
