package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.Main;
import io.github.seud0nym.moneyredux.importer.mny.SqliteFiles;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Account numbers scrambled by Money itself: those of sample.mny, against its account report. Its
 * marker account has another number than the one users are given now (40 digits, made before it was
 * chosen), so this test passes that one.
 */
class SampleAccountNumbersTest {

  private static final String SAMPLE_MARKER = "1234567890".repeat(4);

  @TempDir static Path tmp;

  @Test
  void everyNumberIsReadAndTheNumberUsersAreGivenIsNoticedAsWrong() throws Exception {
    PrintStream none = new PrintStream(OutputStream.nullOutputStream());
    Path sample = Path.of(getClass().getResource("/synthetic/sample.mny").toURI());
    assertEquals(
        0,
        Main.run(
            new String[] {
              "raw",
              "--money",
              sample.toString(),
              "--out",
              tmp.toString(),
              "--logs",
              tmp.resolve("logs").toString()
            },
            Map.of(),
            none));
    List<Accounts.Row> rows = new ArrayList<>();
    Map<Long, String> names = new TreeMap<>();
    Map<Long, String> scrambled;
    try (RawReader raw =
        RawReader.open(tmp.resolve("raw.sqlite"), SqliteFiles.PLAIN, Log.consoleOnly(none))) {
      try (Statement st = raw.connection().createStatement();
          ResultSet rs = st.executeQuery("SELECT hacct, szFull FROM ACCT")) {
        while (rs.next()) {
          names.put(rs.getLong(1), rs.getString(2));
          rows.add(
              new Accounts.Row(
                  rs.getLong(1),
                  rs.getString(2),
                  0L,
                  null,
                  "0",
                  false,
                  null,
                  null,
                  false,
                  null,
                  null));
        }
      }
      scrambled = raw.exactText("ACCT", "hacct", "mNum");
    }

    AccountNumbers.Result r = AccountNumbers.decode(rows, scrambled, SAMPLE_MARKER);
    assertEquals(AccountNumbers.Outcome.UNLOCKED, r.outcome());
    Map<String, String> last4 = new TreeMap<>();
    r.byAccount()
        .forEach(
            (id, n) -> {
              if (n.state() != AccountNumbers.State.NONE) {
                last4.put(names.get(id), n.last4());
              }
            });
    assertEquals(
        Map.of(
            "Bank", "0623", "Cheque with Overdraft", "4968", "Current", "2857", "Savings", "7678"),
        last4);

    assertEquals(
        AccountNumbers.Outcome.MARKER_NUMBER_WRONG,
        AccountNumbers.decode(rows, scrambled, AccountNumbers.MARKER_NUMBER).outcome());
  }
}
