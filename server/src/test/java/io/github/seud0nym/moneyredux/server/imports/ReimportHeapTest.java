package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A re-import of {@value #TXNS} transactions with a line each, in a JVM whose heap is {@value
 * #HEAP} (issue #502). It must not hold the values of every row: when it held them three times over
 * (the fresh copy, the book, and the book read again to check it), this ran out of memory in twice
 * the heap. Synthetic data only.
 */
class ReimportHeapTest {

  static final String HEAP = "64m";
  static final int TXNS = 20_000;
  private static final String OK = "REIMPORT_OK";

  @TempDir Path tmp;

  @Test
  void aReimportDoesNotHoldEveryRow() throws IOException, InterruptedException {
    Path first = staging("first.sqlite").path();
    // One changed, one gone and one new, so that rows are written as well as compared.
    Path second =
        staging("second.sqlite")
            .set("txn", 1_000_001, "memo", "CANARY_CHANGED")
            .exec("delete from txn_split where txn_id = 1000002")
            .exec("delete from txn where id = 1000002")
            .txn(1_000_000L + TXNS + 1, 101, "2024-03-01", -100)
            .split(1_000_000L + TXNS + 1, 0, 301L, -100, null)
            .path();
    Path java = Path.of(System.getProperty("java.home"), "bin", "java");
    Path output = tmp.resolve("child.txt");
    Process p =
        new ProcessBuilder(
                java.toString(),
                "-Xmx" + HEAP,
                "-XX:+UseSerialGC",
                "-cp",
                System.getProperty("java.class.path"),
                Child.class.getName(),
                tmp.toString(),
                first.toString(),
                second.toString())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
    boolean finished = p.waitFor(180, TimeUnit.SECONDS);
    if (!finished) {
      p.destroyForcibly().waitFor();
    }
    String out = Files.readString(output, StandardCharsets.UTF_8);
    assertTrue(finished, "the child JVM did not finish");
    assertEquals(0, p.exitValue(), out);
    assertTrue(out.contains(OK), out);
  }

  private StagingFixture staging(String name) {
    return StagingFixture.create(tmp, name)
        .account(101, "CANARY_BANK", "bank", "2024-01-01", 0)
        .category(301, null, "CANARY_FOOD", "expense")
        .payee(201, "CANARY_SHOP", null, false)
        .exec(
            "with recursive n (i) as (select 1 union all select i + 1 from n where i < ?)"
                + " insert into txn (id, account_id, posted_on, payee_id, memo, amount_cents)"
                + " select 1000000 + i, 101, '2024-02-01', 201, 'CANARY_MEMO ' || i, -i from n",
            TXNS)
        .exec(
            "insert into txn_split (txn_id, split_no, category_id, amount_cents, memo)"
                + " select id, 0, 301, amount_cents, 'CANARY_LINE ' || id from txn");
  }

  /** Runs in the child JVM. Prints counts and a fixed marker only. */
  static final class Child {
    public static void main(String[] args) {
      try (BookFixture bk = BookFixture.create(Path.of(args[0]), true)) {
        MnyImport.run(bk.book, Path.of(args[1]), bk.log);
        ImportResult r = MnyImport.run(bk.book, Path.of(args[2]), bk.log);
        if (r.synced("txn", SyncAction.INSERTED) != 1
            || r.synced("txn", SyncAction.UPDATED) != 1
            || r.synced("txn", SyncAction.DELETED) != 1
            || bk.dsl().fetchCount(TXN, TXN.MNY_ID.isNotNull()) != TXNS) {
          System.exit(2);
        }
        System.out.println(OK);
      } catch (ImportException e) {
        System.out.println(e.reason());
        System.exit(3);
      }
    }
  }
}
