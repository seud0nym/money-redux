package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import java.nio.file.Path;
import java.time.InstantSource;

/** STUB (issue #437): server mode's sign-in. */
public final class SignIn {

  static final String ACCOUNTS_FILE = "sign-in.json";
  static final String CODE_FILE = "sign-in-code.txt";

  private SignIn() {}

  public static SignIn open(Path folder, Log log) {
    return open(
        folder, log, new UnlockThrottle(), InstantSource.system(), PasswordKey.Params.DEFAULT);
  }

  static SignIn open(
      Path folder,
      Log log,
      UnlockThrottle throttle,
      InstantSource clock,
      PasswordKey.Params params) {
    return new SignIn();
  }
}
