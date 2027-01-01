package io.github.seud0nym.moneyredux.importer.mny.stage;

import static io.github.seud0nym.moneyredux.importer.mny.stage.RawReader.Want.BOOL;
import static io.github.seud0nym.moneyredux.importer.mny.stage.RawReader.Want.DATE;
import static io.github.seud0nym.moneyredux.importer.mny.stage.RawReader.Want.DECIMAL;
import static io.github.seud0nym.moneyredux.importer.mny.stage.RawReader.Want.INT;
import static io.github.seud0nym.moneyredux.importer.mny.stage.RawReader.Want.REAL;
import static io.github.seud0nym.moneyredux.importer.mny.stage.RawReader.Want.TEXT;

import io.github.seud0nym.moneyredux.common.log.Ident;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.PrivateOutput;
import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Result;
import io.github.seud0nym.moneyredux.importer.mny.SqliteFiles;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import io.github.seud0nym.moneyredux.importer.mny.Version;
import io.github.seud0nym.moneyredux.importer.mny.log.Code;
import io.github.seud0nym.moneyredux.importer.mny.log.Field;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Builds staging.sqlite from raw.sqlite: accounts, categories, payees (roadmap step 2),
 * transactions, transfers and splits (step 3), with a balance check against figures the user copies
 * from Money.
 *
 * <p>The file is built as {@code staging.sqlite.tmp} and renamed over {@code staging.sqlite} only
 * when every entity's counts reconcile, the foreign key and integrity checks pass, and every {@code
 * v_chk_*} view is empty. A failed run leaves any previous staging file untouched. After
 * publishing, the private report is written for the user.
 */
public final class Stager {

  public static final String FILE_NAME = "staging.sqlite";
  static final String TMP_NAME = "staging.sqlite.tmp";
  static final List<String> SCHEMA_RESOURCES =
      List.of(
          "/schema/0001_staging.sql",
          "/schema/0002_classifications_loyalty.sql",
          "/schema/0003_investments.sql",
          "/schema/0004_loans.sql",
          "/schema/0005_budgets.sql",
          "/schema/0006_institutions.sql",
          "/schema/0007_payees_classifications.sql",
          "/schema/0008_source_identity.sql",
          "/schema/0009_bill_links.sql",
          "/schema/0010_holding_values.sql",
          "/schema/0011_card_payment.sql",
          "/schema/0012_category_grouping.sql",
          "/schema/0013_schedule_line_transfer.sql",
          "/schema/0014_auto_enter_days.sql",
          "/schema/0015_account_numbers.sql",
          "/schema/0016_full_account_numbers.sql",
          "/schema/0017_category_flags.sql",
          "/schema/0018_source_file_id.sql");
  static final String SCHEMA_VERSION = "18";
  private static final int MAX_CHECK_IDS = 20;

  /** Columns the transform reads. Names are Money's (see docs/money-notes.md). */
  static final Map<String, List<RawReader.Need>> NEEDS = needs();

  private static Map<String, List<RawReader.Need>> needs() {
    Map<String, List<RawReader.Need>> m = new LinkedHashMap<>();
    m.put(
        "ACCT",
        List.of(
            need("hacct", INT),
            need("szFull", TEXT),
            need("at", INT),
            need("dtOpen", DATE),
            need("amtOpen", DECIMAL),
            need("fClosed", BOOL),
            need("hacctRel", INT),
            need("hfi", INT),
            need("fFavorite", BOOL),
            need("amtLimit", DECIMAL),
            need("mComment", TEXT)));
    m.put(
        "FI",
        List.of(
            need("hfi", INT), need("szFull", TEXT), need("fHidden", BOOL), need("mComment", TEXT)));
    m.put(
        "CAT",
        List.of(
            need("hcat", INT),
            need("hcatParent", INT),
            need("szFull", TEXT),
            need("lType", INT),
            need("fHidden", BOOL),
            need("fTax", BOOL)));
    m.put(
        "PAY",
        List.of(
            need("hpay", INT),
            need("szFull", TEXT),
            need("hpayParent", INT),
            need("fHidden", BOOL)));
    m.put(
        "TRN",
        List.of(
            need("htrn", INT),
            need("hacct", INT),
            need("dt", DATE),
            need("amt", DECIMAL),
            need("szId", TEXT),
            need("lHpay", INT),
            need("mMemo", TEXT),
            need("grftt", INT),
            need("cs", INT),
            need("hcat", INT),
            need("lHcls1", INT),
            need("lHcls2", INT),
            need("act", INT),
            need("hsec", INT)));
    m.put("TRN_SPLIT", List.of(need("htrn", INT), need("htrnParent", INT), need("iSplit", INT)));
    m.put("TRN_XFER", List.of(need("htrnFrom", INT), need("htrnLink", INT)));
    m.put(
        "CT",
        List.of(need("hct", INT), need("szFull", TEXT), need("fldTrn", INT), need("ctid", INT)));
    m.put(
        "BILL",
        List.of(
            need("hbill", INT),
            need("st", INT),
            need("frq", INT),
            need("cFrqInst", REAL),
            need("dt", DATE),
            need("iinstNextUnpaid", INT),
            need("dtMax", DATE),
            need("cInstMax", INT),
            need("itrnLink", INT),
            need("hbillHead", INT),
            need("iinst", INT),
            need("lHtrn", INT),
            need("cEstInst", INT),
            need("cDaysAutoEnter", INT)));
    m.put(
        "SEC",
        List.of(
            need("hsec", INT),
            need("szFull", TEXT),
            need("szSymbol", TEXT),
            need("sct", INT),
            need("fHidden", BOOL)));
    m.put(
        "SP", List.of(need("hsp", INT), need("hsec", INT), need("dt", DATE), need("dPrice", REAL)));
    m.put(
        "TRN_INV",
        List.of(
            need("htrn", INT),
            need("dPrice", REAL),
            need("qty", REAL),
            need("amtCmn", DECIMAL),
            need("lott", INT),
            need("amtInt", DECIMAL)));
    m.put(
        "LOT",
        List.of(
            need("hlot", INT),
            need("hacct", INT),
            need("hsec", INT),
            need("qty", REAL),
            need("dtOpen", DATE),
            need("dtClose", DATE),
            need("htrnOpen", INT),
            need("htrnClose", INT),
            need("hlotOpen", INT),
            need("lott", INT)));
    m.put(
        "PGM",
        List.of(
            need("hpgm", INT),
            need("pgmt", INT),
            need("szFull", TEXT),
            need("unitt", INT),
            need("fClosed", BOOL),
            need("dPeriodExpire", REAL),
            need("mMemo", TEXT),
            need("mURL", TEXT)));
    m.put(
        "AWD",
        List.of(
            need("hawd", INT),
            need("hpgm", INT),
            need("lHacct", INT),
            need("awdt", INT),
            need("dt", DATE),
            need("dUnits", REAL),
            need("mMemo", TEXT),
            need("fExpireEntered", BOOL),
            need("dtExpire", DATE)));
    return m;
  }

  private static RawReader.Need need(String column, RawReader.Want want) {
    return new RawReader.Need(column, want);
  }

  private final SqliteFiles files;
  private final boolean fullAccountNumbers;
  private final Log log;
  private Map<Long, Map<BalanceComponents.Key, BalanceComponents.Sum>> lastComponents = Map.of();
  private List<BalanceSearch.ActRule> lastActRules = List.of();
  private List<BalanceSearch.RowCandidate> lastCandidates = List.of();
  private List<BalanceSearch.ScheduleCandidate> lastScheduleCandidates = List.of();
  private BalanceCheck.Outcome lastValues;
  // Accounts with no usable holdings value, by id: the number of such holdings (at least 1).
  private Map<Long, Long> lastUnvaluedBalances = Map.of();
  private Map<Long, Long> lastUnvaluedValues = Map.of();
  private List<ValueSearch.Rule> lastQtyRules = List.of();
  // private Map<Long, Long> lastValueCents = Map.of();
  private ScheduleCheck.Outcome lastScheduleCheck;

  /**
   * @param files whether the raw archive is read, and staging written, plain or encrypted
   * @param fullAccountNumbers whether whole account numbers are staged, not only their last four
   */
  public Stager(SqliteFiles files, boolean fullAccountNumbers, Log log) {
    this.files = files;
    this.fullAccountNumbers = fullAccountNumbers;
    this.log = log;
  }

  public record Summary(Result result, int mismatches, int checksFailed) {}

  /**
   * BGT, BGT_BKT, BGT_ITM and SAV_GOAL, read only when the file has them (older Money versions may
   * not).
   */
  private static void readBudgets(
      RawReader raw,
      Connection c,
      List<Budgets.BudgetRow> bgt,
      List<Budgets.GroupRow> bkt,
      List<Budgets.ItemRow> itm,
      List<Budgets.GoalRow> goal) {
    if (!raw.hasColumn("BGT", "hbgt")) {
      return;
    }
    StepFailure.guard(
        Step.READ_RAW,
        () -> {
          try (Statement st = c.createStatement()) {
            try (ResultSet rs =
                st.executeQuery(
                    "SELECT hbgt, bf, dtStart, dtEnd, frq, cFrqInst, fSimple,"
                        + " grfBgtStep FROM BGT")) {
              while (rs.next()) {
                bgt.add(
                    new Budgets.BudgetRow(
                        rs.getLong(1),
                        RawReader.getLong(rs, 2),
                        rs.getString(3),
                        rs.getString(4),
                        RawReader.getLong(rs, 5),
                        RawReader.getDouble(rs, 6),
                        RawReader.getLong(rs, 7),
                        RawReader.getLong(rs, 8)));
              }
            }
            if (raw.hasColumn("BGT_BKT", "hbgtbkt")) {
              try (ResultSet rs =
                  st.executeQuery("SELECT hbgtbkt, hbgt, bbt, szFull FROM BGT_BKT")) {
                while (rs.next()) {
                  bkt.add(
                      new Budgets.GroupRow(
                          rs.getLong(1),
                          RawReader.getLong(rs, 2),
                          RawReader.getLong(rs, 3),
                          rs.getString(4)));
                }
              }
            }
            if (raw.hasColumn("BGT_ITM", "hbgtitm")) {
              StringBuilder cols = new StringBuilder();
              for (int i = 1; i <= 12; i++) {
                cols.append(", amt").append(i);
              }
              try (ResultSet rs =
                  st.executeQuery(
                      "SELECT hbgtitm, hbgt, hcat, szFull, bif, amtPerFrq, hbgtbkt,"
                          + " frq, cFrqInst, dt, hbgtitmLink, amtAlert, grfFlags"
                          + cols
                          + " FROM BGT_ITM")) {
                while (rs.next()) {
                  List<String> slots = new ArrayList<>();
                  for (int i = 0; i < 12; i++) {
                    slots.add(rs.getString(14 + i));
                  }
                  itm.add(
                      new Budgets.ItemRow(
                          rs.getLong(1),
                          RawReader.getLong(rs, 2),
                          RawReader.getLong(rs, 3),
                          rs.getString(4),
                          RawReader.getLong(rs, 5),
                          rs.getString(6),
                          slots,
                          RawReader.getLong(rs, 7),
                          RawReader.getLong(rs, 8),
                          RawReader.getDouble(rs, 9),
                          rs.getString(10),
                          RawReader.getLong(rs, 11),
                          rs.getString(12),
                          RawReader.getLong(rs, 13)));
                }
              }
            }
            if (raw.hasColumn("SAV_GOAL", "hsavgoal")) {
              try (ResultSet rs =
                  st.executeQuery("SELECT hsavgoal, szFull, dt, amt, hbgt FROM SAV_GOAL")) {
                while (rs.next()) {
                  goal.add(
                      new Budgets.GoalRow(
                          rs.getLong(1),
                          rs.getString(2),
                          rs.getString(3),
                          rs.getString(4),
                          RawReader.getLong(rs, 5)));
                }
              }
            }
          }
          return null;
        });
  }

  /** Counts describing the rows that carry the grftt bits whose meaning is not known. */
  private void logFlagProfile(Transformed t) {
    Set<Long> staged = new HashSet<>();
    t.accounts().accounts().forEach(x -> staged.add(x.id()));
    List<Long> templates = new ArrayList<>();
    t.bills()
        .forEach(
            b -> {
              if (b.lHtrn() != null) {
                templates.add(b.lHtrn());
              }
            });
    FlagProfile.Result r =
        FlagProfile.profile(
            t.trnRows(),
            t.splitLinks(),
            t.xferLinks(),
            staged,
            templates,
            t.billOfTxn().keySet(),
            t.runDate());
    r.features()
        .forEach(
            (bit, m) ->
                m.forEach(
                    (f, n) ->
                        log.event(Code.STAGE_FLAG_FEATURE)
                            .with(Field.BIT, bit)
                            .with(Field.FEATURE, f)
                            .with(Field.COUNT, n)
                            .emit()));
    r.coBits()
        .forEach(
            (bit, m) ->
                m.forEach(
                    (o, n) ->
                        log.event(Code.STAGE_FLAG_COBIT)
                            .with(Field.BIT, bit)
                            .with(Field.OTHER_BIT, o)
                            .with(Field.COUNT, n)
                            .emit()));
  }

  private record Transformed(
      Institutions.Result institutions,
      Accounts.Result accounts,
      Categories.Result categories,
      Payees.Result payees,
      Transactions.Result txns,
      Classifications.Result classes,
      Loyalty.Result loyalty,
      List<Transactions.Row> trnRows,
      List<Transactions.SplitLink> splitLinks,
      LocalDate runDate,
      Investments.Result invest,
      Map<String, Map<Long, Integer>> billProfile,
      Schedules.Result schedules,
      List<BillProfile.Row> bills,
      Map<Long, Long> billOfTxn,
      List<Transactions.XferLink> xferLinks,
      Map<Long, Loans.Loan> loans,
      Budgets.Result budgets,
      BillLinks.Result billLinks,
      CardPayments.Result cardPayments,
      AccountNumbers.Result accountNumbers) {
    int stagedRows() {
      return institutions.institutions().size()
          + accounts.accounts().size()
          + categories.categories().size()
          + payees.payees().size()
          + txns.txns().size()
          + txns.splits().size()
          + classes.classifications().size()
          + classes.values().size()
          + txns.classifications().size()
          + txns.splitTransfers().size()
          + txns.splitClassifications().size()
          + txns.investments().size()
          + invest.securities().size()
          + invest.prices().size()
          + invest.holdings().size()
          + invest.lots().size()
          + schedules.schedules().size()
          + schedules.splits().size()
          + loyalty.programs().size()
          + loyalty.awards().size();
    }
  }

  /**
   * @param privateDir where the private report goes and the check inputs are, or null for no report
   *     and no check inputs
   */
  public Summary stage(Path rawFile, Path outDir, Path privateDir, LocalDate runDate) {
    if (!Files.isDirectory(outDir)) {
      throw StepFailure.of(Step.ARGS, Reason.OUT_DIR_NOT_A_DIRECTORY);
    }
    // Before any work: a shared private directory would expose the report (names and amounts).
    if (privateDir != null) {
      StepFailure.guard(
          Step.REPORT,
          () -> {
            PrivateOutput.directory(Step.REPORT, privateDir);
            return null;
          });
    }
    Transformed t;
    String extractedAt;
    String sourceSize;
    String sourceMtime;
    String sourceIdentity;
    String sourceFileId;
    try (RawReader raw = RawReader.open(rawFile, files, log)) {
      raw.require(NEEDS);
      raw.profile(NEEDS);
      t = read(raw, runDate);
      extractedAt = StepFailure.guard(Step.READ_RAW, () -> raw.meta("extracted_at"));
      sourceSize = StepFailure.guard(Step.READ_RAW, () -> raw.meta("source_size_bytes"));
      sourceMtime = StepFailure.guard(Step.READ_RAW, () -> raw.meta("source_mtime"));
      sourceIdentity = StepFailure.guard(Step.READ_RAW, () -> raw.meta("source_identity"));
      sourceFileId = raw.fileId();
    }
    if (sourceIdentity == null) {
      // An archive from before the identity was recorded: the server would refuse its staging.
      throw StepFailure.of(Step.READ_RAW, Reason.RAW_IDENTITY_MISSING);
    }

    for (Map.Entry<Long, Integer> e : t.accounts().countByType().entrySet()) {
      log.event(Code.STAGE_ACCOUNT_KIND)
          .with(Field.SRC_TYPE, e.getKey())
          .with(Field.KIND, AccountKind.fromMoneyType(e.getKey()))
          .with(Field.COUNT, e.getValue())
          .emit();
    }
    if (!t.accounts().unknownTypes().isEmpty()) {
      for (Map.Entry<Long, Integer> e : t.accounts().unknownTypes().entrySet()) {
        log.event(Code.STAGE_UNKNOWN_ACCOUNT_TYPE)
            .with(Field.SRC_TYPE, e.getKey())
            .with(Field.COUNT, e.getValue())
            .emit();
      }
      throw StepFailure.of(Step.TRANSFORM, Reason.UNKNOWN_ACCOUNT_TYPE);
    }
    log.event(Code.STAGE_ACCOUNT_NUMBERS)
        .with(Field.ACCOUNT_NUMBERS, t.accountNumbers().outcome())
        .with(Field.DECODED, t.accountNumbers().count(AccountNumbers.State.DECODED))
        .with(Field.LOCKED, t.accountNumbers().count(AccountNumbers.State.LOCKED))
        .with(Field.TOO_LONG, t.accountNumbers().unread().tooLong())
        .with(Field.KEY_SYMBOLS, t.accountNumbers().unread().keySymbols())
        .with(Field.NOT_LATIN, t.accountNumbers().unread().notLatin())
        .emit();
    for (Map.Entry<Long, CardPayments.CodeCount> e : t.cardPayments().byCode().entrySet()) {
      log.event(Code.STAGE_CARD_PAYMENT)
          .with(Field.SRC_TYPE, e.getKey())
          .with(Field.COUNT, e.getValue().cards())
          .with(Field.WITH_SPENDING, e.getValue().withSpending())
          .with(Field.WITH_STATEMENT_DAY, e.getValue().withStatementDay())
          .emit();
    }
    for (Map.Entry<Categories.TypeCount, Integer> e : t.categories().typeCounts().entrySet()) {
      log.event(Code.STAGE_CATEGORY_TYPE)
          .with(Field.DEPTH, e.getKey().depth())
          .with(Field.SRC_TYPE, e.getKey().lType())
          .with(Field.COUNT, e.getValue())
          .emit();
    }
    logAdjustments(Entity.INSTITUTION, t.institutions().tally());
    logAdjustments(Entity.ACCOUNT, t.accounts().tally());
    logAdjustments(Entity.ACCOUNT, t.cardPayments().tally());
    logAdjustments(Entity.CATEGORY, t.categories().tally());
    logAdjustments(Entity.PAYEE, t.payees().tally());
    for (Map.Entry<Integer, Integer> e : t.txns().flagBits().entrySet()) {
      log.event(Code.STAGE_FLAG_BIT)
          .with(Field.BIT, e.getKey())
          .with(Field.COUNT, e.getValue())
          .emit();
    }
    logFlagProfile(t);
    for (Map.Entry<Long, Integer> e : t.txns().clearedCodes().entrySet()) {
      log.event(Code.STAGE_CLEARED_CODE)
          .with(Field.SRC_TYPE, e.getKey())
          .with(Field.COUNT, e.getValue())
          .emit();
    }
    logAdjustments(Entity.TXN, t.txns().tally());
    logAdjustments(Entity.TXN, t.billLinks().tally());
    for (Map.Entry<Adjustment, Integer> e : t.txns().orphanParentReasons().entrySet()) {
      log.event(Code.STAGE_ORPHAN_PARENT)
          .with(Field.ADJUSTMENT, e.getKey())
          .with(Field.COUNT, e.getValue())
          .emit();
    }
    int shown = 0;
    for (Transactions.SplitMismatch m : t.txns().splitMismatches()) {
      if (shown++ == MAX_CHECK_IDS) {
        break;
      }
      log.event(Code.STAGE_SPLIT_MISMATCH)
          .with(Field.ID, m.txnId())
          .with(Field.COUNT, m.children())
          .with(Field.VOID_COUNT, m.voidChildren())
          .with(Field.DIFF_SIGN, Sign.of(m.diff()))
          .with(Field.DIFF_DIGITS, BalanceCheck.digits(m.diff()))
          .with(Field.MATCH_WITHOUT_VOID, m.matchesWithoutVoid())
          .emit();
    }
    logAdjustments(Entity.CLASSIFICATION, t.classes().tally());
    logAdjustments(Entity.SCHEDULE, t.schedules().tally());
    List<Schedules.Schedule> due = BalanceSearch.due(t.schedules().schedules(), t.runDate());
    if (!due.isEmpty()) {
      log.event(Code.STAGE_SCHEDULES_DUE).with(Field.COUNT, due.size()).emit();
      due.stream()
          .limit(MAX_CHECK_IDS)
          .forEach(s -> log.event(Code.STAGE_SCHEDULE_DUE).with(Field.ID, s.id()).emit());
    }
    logAdjustments(Entity.BUDGET, t.budgets().tally());
    for (Budgets.Budget b :
        t.budgets().budgets()) { // structure only: which flags each budget row carries
      if (b.srcFlags() != null) {
        log.event(Code.STAGE_CODE_COUNT)
            .with(Field.ENTITY, Entity.BUDGET)
            .with(Field.COLUMN, Ident.of("bf", 0))
            .with(Field.SRC_TYPE, b.srcFlags())
            .with(Field.COUNT, 1)
            .emit();
      }
      log.event(Code.STAGE_CODE_COUNT)
          .with(Field.ENTITY, Entity.BUDGET)
          .with(Field.COLUMN, Ident.of("fSimple", 0))
          .with(Field.SRC_TYPE, b.mode().equals("essential") ? 1 : 0)
          .with(Field.COUNT, 1)
          .emit();
    }
    t.schedules()
        .activeByFrequency()
        .forEach(
            (freq, n) ->
                log.event(Code.STAGE_CODE_COUNT)
                    .with(Field.ENTITY, Entity.SCHEDULE)
                    .with(Field.COLUMN, Ident.of("active." + freq, 0))
                    .with(Field.SRC_TYPE, 1)
                    .with(Field.COUNT, n)
                    .emit());
    t.billProfile()
        .forEach(
            (col, codes) ->
                codes.forEach(
                    (code, n) ->
                        log.event(Code.STAGE_CODE_COUNT)
                            .with(Field.ENTITY, Entity.SCHEDULE)
                            .with(Field.COLUMN, Ident.of(col, 0))
                            .with(Field.SRC_TYPE, code)
                            .with(Field.COUNT, n)
                            .emit()));
    logAdjustments(Entity.LOYALTY_AWARD, t.loyalty().tally());
    for (Map.Entry<Long, Integer> e : t.loyalty().awardTypes().entrySet()) {
      log.event(Code.STAGE_CODE_COUNT)
          .with(Field.ENTITY, Entity.LOYALTY_AWARD)
          .with(Field.COLUMN, Ident.of("awdt", 0))
          .with(Field.SRC_TYPE, e.getKey())
          .with(Field.COUNT, e.getValue())
          .emit();
    }

    Path tmp = outDir.resolve(TMP_NAME);
    boolean published = false;
    boolean written = false;
    Summary summary;
    BalanceCheck.Outcome balances;
    try {
      StepFailure.guard(
          Step.WRITE_STAGING,
          () -> {
            Files.deleteIfExists(tmp);
            PrivateOutput.createFile(Step.WRITE_STAGING, tmp, files);
            return null;
          });
      try (Connection conn = StepFailure.guard(Step.WRITE_STAGING, () -> files.open(tmp, false))) {
        StepFailure.guard(
            Step.WRITE_STAGING,
            () -> {
              write(
                  conn,
                  t,
                  fullAccountNumbers,
                  extractedAt,
                  sourceSize,
                  sourceMtime,
                  sourceIdentity,
                  sourceFileId);
              return null;
            });
        written = true;
        summary = StepFailure.guard(Step.CHECK, () -> check(conn, t));
        balances = StepFailure.guard(Step.CHECK, () -> balances(conn, t, privateDir));
        StepFailure.guard(
            Step.CHECK,
            () -> {
              values(conn, t, privateDir);
              scheduleCheck(t, privateDir, rawFile);
              return null;
            });
      } catch (SQLException e) {
        throw StepFailure.wrap(Step.WRITE_STAGING, e);
      }
      if (summary.result() == Result.PASS) {
        StepFailure.guard(
            Step.PUBLISH,
            () -> {
              Files.move(
                  tmp,
                  outDir.resolve(FILE_NAME),
                  StandardCopyOption.REPLACE_EXISTING,
                  StandardCopyOption.ATOMIC_MOVE);
              return null;
            });
        published = true;
        log.event(Code.STAGE_PUBLISHED).with(Field.ROWS, t.stagedRows()).emit();
      } else {
        log.event(Code.STAGE_DISCARDED)
            .with(
                Field.REASON,
                summary.mismatches() > 0 ? Reason.COUNT_MISMATCH : Reason.CHECK_FAILED)
            .emit();
      }
    } finally {
      if (!published) {
        try {
          Files.deleteIfExists(tmp);
        } catch (Throwable e) {
          log.event(Code.CLEANUP_FAILED)
              .with(Field.STEP, Step.CLEANUP)
              .with(Field.EXCEPTION, e)
              .emit();
        }
      }
    }
    boolean wasPublished = published;
    if (written && privateDir != null) {
      int lines =
          StepFailure.guard(
              Step.REPORT,
              () ->
                  PrivateReport.write(
                      privateDir,
                      extractedAt,
                      wasPublished,
                      t.accounts(),
                      t.categories(),
                      t.payees(),
                      balances,
                      lastUnvaluedBalances,
                      t.classes(),
                      t.txns(),
                      t.loyalty(),
                      lastComponents,
                      lastActRules,
                      lastCandidates,
                      lastScheduleCandidates,
                      t.invest(),
                      lastValues,
                      lastUnvaluedValues,
                      lastQtyRules,
                      t.schedules(),
                      t.runDate(),
                      lastScheduleCheck));
      log.event(Code.REPORT_WRITTEN)
          .with(Field.ROWS, lines)
          .with(Field.PUBLISHED, wasPublished)
          .emit();
    }
    return summary;
  }

  private void logAdjustments(Entity entity, Tally tally) {
    for (Map.Entry<Adjustment, Integer> e : tally.asMap().entrySet()) {
      log.event(Code.STAGE_ADJUSTED)
          .with(Field.ENTITY, entity)
          .with(Field.ADJUSTMENT, e.getKey())
          .with(Field.COUNT, e.getValue())
          .emit();
    }
  }

  private Transformed read(RawReader raw, LocalDate runDate) {
    Connection c = raw.connection();
    boolean catHasHct = raw.hasColumn("CAT", "hct");
    Map<Long, Long> billOfTxn = new HashMap<>();
    Map<Long, Long> instOfTxn = new HashMap<>();
    if (raw.hasColumn("TRN", "hbillHead")) {
      // TRN.iinst: the occurrence a bill payment paid (0 the first; docs/money-notes.md).
      String iinst = raw.hasColumn("TRN", "iinst") ? "iinst" : "NULL";
      StepFailure.guard(
          Step.READ_RAW,
          () -> {
            try (Statement st = c.createStatement();
                ResultSet rs =
                    st.executeQuery(
                        "SELECT htrn, hbillHead, "
                            + iinst
                            + " FROM TRN WHERE hbillHead IS NOT NULL AND hbillHead != -1")) {
              while (rs.next()) {
                billOfTxn.put(rs.getLong(1), rs.getLong(2));
                Long inst = RawReader.getLong(rs, 3);
                if (inst != null) {
                  instOfTxn.put(rs.getLong(1), inst);
                }
              }
            }
            return null;
          });
    }
    // TRN.fCCPmt: a credit card payment's template (docs/money-notes.md). Null: no such column.
    Set<Long> cardPaymentTrn = raw.hasColumn("TRN", "fCCPmt") ? new HashSet<>() : null;
    if (cardPaymentTrn != null) {
      StepFailure.guard(
          Step.READ_RAW,
          () -> {
            try (Statement st = c.createStatement();
                ResultSet rs =
                    st.executeQuery(
                        "SELECT htrn FROM TRN WHERE fCCPmt IS NOT NULL AND fCCPmt != 0")) {
              while (rs.next()) {
                cardPaymentTrn.add(rs.getLong(1));
              }
            }
            return null;
          });
    }
    String lastSkipped = raw.hasColumn("BILL", "iinstLastSkipped") ? "iinstLastSkipped" : "NULL";
    List<Budgets.BudgetRow> bgt = new ArrayList<>();
    List<Budgets.GroupRow> bkt = new ArrayList<>();
    List<Budgets.ItemRow> itm = new ArrayList<>();
    List<Budgets.GoalRow> goal = new ArrayList<>();
    readBudgets(raw, c, bgt, bkt, itm, goal);
    List<Loans.Row> loanRows = new ArrayList<>();
    if (raw.hasColumn("ACCT", "amtPayment")) {
      String rateUser = raw.hasColumn("ACCT", "rateUser") ? "rateUser" : "NULL";
      String rateCalc = raw.hasColumn("ACCT", "rateCalc") ? "rateCalc" : "NULL";
      String balloon = raw.hasColumn("ACCT", "amtBalloon") ? "amtBalloon" : "NULL";
      String count = raw.hasColumn("ACCT", "iPmtMax") ? "iPmtMax" : "NULL";
      String intCat = raw.hasColumn("ACCT", "hcatInterest") ? "hcatInterest" : "NULL";
      StepFailure.guard(
          Step.READ_RAW,
          () -> {
            try (Statement st = c.createStatement();
                ResultSet rs =
                    st.executeQuery(
                        "SELECT hacct, "
                            + rateUser
                            + ", "
                            + rateCalc
                            + ", amtPayment, "
                            + balloon
                            + ", "
                            + count
                            + ", "
                            + intCat
                            + " FROM ACCT WHERE at = 6")) { // at 6: loan (AccountKind)
              while (rs.next()) {
                loanRows.add(
                    new Loans.Row(
                        rs.getLong(1),
                        RawReader.getDouble(rs, 2),
                        RawReader.getDouble(rs, 3),
                        rs.getString(4),
                        rs.getString(5),
                        RawReader.getLong(rs, 6),
                        RawReader.getLong(rs, 7)));
              }
            }
            return null;
          });
    }
    // Not in every Money version (docs/money-notes.md): a missing column reads as null.
    List<CardPayments.Row> cardRows = new ArrayList<>();
    String cpm = raw.hasColumn("ACCT", "cpm") ? "cpm" : "NULL";
    String openRec = raw.hasColumn("ACCT", "dtOpenRec") ? "dtOpenRec" : "NULL";
    String endRec = raw.hasColumn("ACCT", "dtEndRec") ? "dtEndRec" : "NULL";
    StepFailure.guard(
        Step.READ_RAW,
        () -> {
          try (Statement st = c.createStatement();
              ResultSet rs =
                  st.executeQuery(
                      "SELECT hacct, " + cpm + ", " + openRec + ", " + endRec + " FROM ACCT")) {
            while (rs.next()) {
              cardRows.add(
                  new CardPayments.Row(
                      rs.getLong(1), RawReader.getLong(rs, 2), rs.getString(3), rs.getString(4)));
            }
          }
          return null;
        });
    Map<Long, Long> cardSpending = new HashMap<>();
    if (raw.hasColumn("ACCT", "amtSpending")) {
      StepFailure.guard(
          Step.READ_RAW,
          () -> {
            try (Statement st = c.createStatement();
                ResultSet rs =
                    st.executeQuery(
                        "SELECT hacct, amtSpending FROM ACCT WHERE amtSpending IS NOT NULL")) {
              while (rs.next()) {
                long cents;
                try {
                  cents = MoneyValues.cents(rs.getString(2));
                } catch (ArithmeticException | NumberFormatException e) {
                  throw StepFailure.of(Step.TRANSFORM, Reason.AMOUNT_NOT_WHOLE_CENTS)
                      .id(rs.getLong(1));
                }
                if (cents != 0) {
                  cardSpending.put(rs.getLong(1), cents);
                }
              }
            }
            return null;
          });
    }
    List<Institutions.Row> fi = new ArrayList<>();
    List<Accounts.Row> acct = new ArrayList<>();
    Map<Long, String> scrambledNumbers =
        raw.hasColumn("ACCT", "mNum") ? raw.exactText("ACCT", "hacct", "mNum") : Map.of();
    List<Categories.Row> cat = new ArrayList<>();
    List<Payees.Row> pay = new ArrayList<>();
    Map<Long, Accounts.TxnSpan> spans = new HashMap<>();
    LocalDate[] fileStart = new LocalDate[1];
    StepFailure.guard(
        Step.READ_RAW,
        () -> {
          try (Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT hfi, szFull, fHidden, mComment FROM FI")) {
              while (rs.next()) {
                fi.add(
                    new Institutions.Row(
                        rs.getLong(1), rs.getString(2), rs.getInt(3) != 0, rs.getString(4)));
              }
            }
            try (ResultSet rs =
                st.executeQuery(
                    "SELECT hacct, szFull, at, dtOpen, amtOpen, fClosed, hacctRel,"
                        + " hfi, fFavorite, amtLimit, mComment FROM ACCT")) {
              while (rs.next()) {
                acct.add(
                    new Accounts.Row(
                        rs.getLong(1),
                        rs.getString(2),
                        RawReader.getLong(rs, 3),
                        rs.getString(4),
                        rs.getString(5),
                        rs.getInt(6) != 0,
                        RawReader.getLong(rs, 7),
                        RawReader.getLong(rs, 8),
                        rs.getInt(9) != 0,
                        rs.getString(10),
                        rs.getString(11)));
              }
            }
            try (ResultSet rs =
                st.executeQuery(
                    "SELECT hcat, hcatParent, szFull, lType, fHidden, fTax, "
                        + (catHasHct ? "hct" : "NULL")
                        + " FROM CAT")) {
              while (rs.next()) {
                cat.add(
                    new Categories.Row(
                        rs.getLong(1),
                        RawReader.getLong(rs, 2),
                        rs.getString(3),
                        RawReader.getLong(rs, 4),
                        rs.getInt(5) != 0,
                        rs.getInt(6) != 0,
                        RawReader.getLong(rs, 7)));
              }
            }
            try (ResultSet rs =
                st.executeQuery("SELECT hpay, szFull, hpayParent, fHidden FROM PAY")) {
              while (rs.next()) {
                pay.add(
                    new Payees.Row(
                        rs.getLong(1),
                        rs.getString(2),
                        RawReader.getLong(rs, 3),
                        rs.getInt(4) != 0));
              }
            }
          }
          // First and last usable dates of each account's transactions, ignoring excluded rows.
          String sql =
              "SELECT hacct, MIN(substr(dt, 1, 10)), MAX(substr(dt, 1, 10)) FROM TRN"
                  + " WHERE hacct IS NOT NULL AND dt >= ? AND dt < ? AND (COALESCE(grftt, 0) & ?) = 0"
                  + " GROUP BY hacct";
          try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, MoneyValues.MIN_DATE.toString());
            ps.setString(2, MoneyValues.MAX_DATE.plusDays(1).toString());
            ps.setLong(3, MoneyValues.GRFTT_EXCLUDED);
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) {
                LocalDate first = LocalDate.parse(rs.getString(2));
                LocalDate last = LocalDate.parse(rs.getString(3));
                spans.put(rs.getLong(1), new Accounts.TxnSpan(first, last));
                if (fileStart[0] == null || first.isBefore(fileStart[0])) {
                  fileStart[0] = first;
                }
              }
            }
          }
          return null;
        });
    List<Transactions.Row> trn = new ArrayList<>();
    List<Transactions.SplitLink> splitLinks = new ArrayList<>();
    List<Transactions.XferLink> xferLinks = new ArrayList<>();
    List<Classifications.Row> ct = new ArrayList<>();
    List<Loyalty.ProgramRow> pgm = new ArrayList<>();
    List<Loyalty.AwardRow> awd = new ArrayList<>();
    List<Investments.SecRow> sec = new ArrayList<>();
    List<Investments.PriceRow> sp = new ArrayList<>();
    List<Investments.DetailRow> inv = new ArrayList<>();
    List<Investments.LotRow> lot = new ArrayList<>();
    List<BillProfile.Row> bills = new ArrayList<>();
    StepFailure.guard(
        Step.READ_RAW,
        () -> {
          try (Statement st = c.createStatement()) {
            try (ResultSet rs =
                st.executeQuery(
                    "SELECT htrn, hacct, dt, amt, szId, lHpay, mMemo, grftt, cs, hcat, lHcls1, lHcls2, act, hsec FROM TRN")) {
              while (rs.next()) {
                Long grftt = RawReader.getLong(rs, 8);
                trn.add(
                    new Transactions.Row(
                        rs.getLong(1),
                        RawReader.getLong(rs, 2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getString(5),
                        RawReader.getLong(rs, 6),
                        rs.getString(7),
                        grftt == null ? 0 : grftt,
                        RawReader.getLong(rs, 9),
                        RawReader.getLong(rs, 10),
                        RawReader.getLong(rs, 11),
                        RawReader.getLong(rs, 12),
                        RawReader.getLong(rs, 13),
                        RawReader.getLong(rs, 14)));
              }
            }
            try (ResultSet rs =
                st.executeQuery("SELECT hsec, szFull, szSymbol, sct, fHidden FROM SEC")) {
              while (rs.next()) {
                sec.add(
                    new Investments.SecRow(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        RawReader.getLong(rs, 4),
                        rs.getInt(5) != 0));
              }
            }
            try (ResultSet rs = st.executeQuery("SELECT hsp, hsec, dt, dPrice FROM SP")) {
              while (rs.next()) {
                sp.add(
                    new Investments.PriceRow(
                        rs.getLong(1), rs.getLong(2), rs.getString(3), dbl(rs, 4)));
              }
            }
            try (ResultSet rs =
                st.executeQuery("SELECT htrn, dPrice, qty, amtCmn, lott, amtInt FROM TRN_INV")) {
              while (rs.next()) {
                inv.add(
                    new Investments.DetailRow(
                        rs.getLong(1),
                        dbl(rs, 2),
                        dbl(rs, 3),
                        rs.getString(4),
                        RawReader.getLong(rs, 5),
                        rs.getString(6)));
              }
            }
            try (ResultSet rs =
                st.executeQuery(
                    "SELECT hlot, hacct, hsec, qty, dtOpen, dtClose, htrnOpen, htrnClose,"
                        + " hlotOpen, lott FROM LOT")) {
              while (rs.next()) {
                lot.add(
                    new Investments.LotRow(
                        rs.getLong(1),
                        rs.getLong(2),
                        rs.getLong(3),
                        dbl(rs, 4),
                        rs.getString(5),
                        rs.getString(6),
                        RawReader.getLong(rs, 7),
                        RawReader.getLong(rs, 8),
                        RawReader.getLong(rs, 9),
                        RawReader.getLong(rs, 10)));
              }
            }
            try (ResultSet rs =
                st.executeQuery(
                    "SELECT hbill, st, frq, cFrqInst, dt, iinstNextUnpaid, dtMax, cInstMax,"
                        + " itrnLink, hbillHead, iinst, lHtrn, cEstInst, cDaysAutoEnter, "
                        + lastSkipped
                        + " FROM BILL")) {
              while (rs.next()) {
                bills.add(
                    new BillProfile.Row(
                        rs.getLong(1),
                        RawReader.getLong(rs, 2),
                        RawReader.getLong(rs, 3),
                        dbl(rs, 4),
                        rs.getString(5),
                        RawReader.getLong(rs, 6),
                        rs.getString(7),
                        RawReader.getLong(rs, 8),
                        RawReader.getLong(rs, 9),
                        RawReader.getLong(rs, 10),
                        RawReader.getLong(rs, 11),
                        RawReader.getLong(rs, 12),
                        RawReader.getLong(rs, 13),
                        RawReader.getLong(rs, 14),
                        RawReader.getLong(rs, 15)));
              }
            }
            try (ResultSet rs = st.executeQuery("SELECT hct, szFull, fldTrn, ctid FROM CT")) {
              while (rs.next()) {
                ct.add(
                    new Classifications.Row(
                        rs.getLong(1),
                        rs.getString(2),
                        RawReader.getLong(rs, 3),
                        RawReader.getLong(rs, 4)));
              }
            }
            try (ResultSet rs =
                st.executeQuery(
                    "SELECT hpgm, pgmt, szFull, unitt, fClosed, dPeriodExpire, mMemo,"
                        + " mURL FROM PGM")) {
              while (rs.next()) {
                double pe = rs.getDouble(6);
                Double period = rs.wasNull() ? null : pe;
                pgm.add(
                    new Loyalty.ProgramRow(
                        rs.getLong(1),
                        RawReader.getLong(rs, 2),
                        rs.getString(3),
                        RawReader.getLong(rs, 4),
                        rs.getInt(5) != 0,
                        period,
                        rs.getString(7),
                        rs.getString(8)));
              }
            }
            try (ResultSet rs =
                st.executeQuery(
                    "SELECT hawd, hpgm, lHacct, awdt, dt, dUnits, mMemo,"
                        + " fExpireEntered, dtExpire FROM AWD")) {
              while (rs.next()) {
                double u = rs.getDouble(6);
                Double units = rs.wasNull() ? null : u;
                awd.add(
                    new Loyalty.AwardRow(
                        rs.getLong(1),
                        rs.getLong(2),
                        RawReader.getLong(rs, 3),
                        RawReader.getLong(rs, 4),
                        rs.getString(5),
                        units,
                        rs.getString(7),
                        rs.getInt(8) != 0,
                        rs.getString(9)));
              }
            }
            try (ResultSet rs = st.executeQuery("SELECT htrn, htrnParent, iSplit FROM TRN_SPLIT")) {
              while (rs.next()) {
                splitLinks.add(
                    new Transactions.SplitLink(rs.getLong(1), rs.getLong(2), rs.getLong(3)));
              }
            }
            try (ResultSet rs = st.executeQuery("SELECT htrnFrom, htrnLink FROM TRN_XFER")) {
              while (rs.next()) {
                xferLinks.add(new Transactions.XferLink(rs.getLong(1), rs.getLong(2)));
              }
            }
          }
          return null;
        });
    return StepFailure.guard(
        Step.TRANSFORM,
        () -> {
          Institutions.Result fis = Institutions.transform(fi);
          Set<Long> institutionIds = new HashSet<>();
          fis.institutions().forEach(x -> institutionIds.add(x.id()));
          Accounts.Result a =
              Accounts.transform(acct, spans, fileStart[0], runDate, institutionIds);
          Set<Long> ctIds = new HashSet<>();
          ct.forEach(x -> ctIds.add(x.hct()));
          Categories.Result cs =
              Categories.transform(cat, ctIds, Classifications.classificationIds(ct));
          Payees.Result p = Payees.transform(pay);
          Set<Long> accountIds = new HashSet<>();
          a.accounts().forEach(x -> accountIds.add(x.id()));
          Set<Long> categoryIds = new HashSet<>();
          cs.categories().forEach(x -> categoryIds.add(x.id()));
          Set<Long> payeeIds = new HashSet<>();
          p.payees().forEach(x -> payeeIds.add(x.id()));
          Classifications.Result cls = Classifications.transform(ct, cs.classValues());
          Set<Long> valueIds = new HashSet<>();
          cls.values().forEach(v -> valueIds.add(v.id()));
          Transactions.Result tx =
              Transactions.transform(
                  trn, splitLinks, xferLinks, accountIds, payeeIds, categoryIds, valueIds);
          Set<Long> stagedIds = new HashSet<>();
          tx.txns().forEach(x -> stagedIds.add(x.id()));
          Set<Long> excludedIds = new HashSet<>();
          Set<Long> allIds = new HashSet<>();
          Map<Long, String> trnDates = new HashMap<>();
          for (Transactions.Row r : trn) {
            allIds.add(r.htrn());
            trnDates.put(r.htrn(), r.dt());
            if ((r.grftt() & MoneyValues.GRFTT_EXCLUDED) != 0) {
              excludedIds.add(r.htrn());
            }
          }
          Map<Long, Loans.Loan> loans = Loans.transform(loanRows, accountIds, categoryIds);
          Map<Long, Long> openings = new HashMap<>();
          a.accounts().forEach(x -> openings.put(x.id(), x.openingCents()));
          Map<Long, List<Transactions.Txn>> loanTxns = new HashMap<>();
          for (Transactions.Txn x : tx.txns()) {
            if (loans.containsKey(x.accountId()) && !x.isVoid()) {
              loanTxns.computeIfAbsent(x.accountId(), k -> new ArrayList<>()).add(x);
            }
          }
          Loans.Balances loanBalances =
              (loanAcct, on) -> {
                long b = openings.getOrDefault(loanAcct, 0L);
                for (Transactions.Txn x : loanTxns.getOrDefault(loanAcct, List.of())) {
                  if (x.postedOn().isBefore(on)) {
                    b += x.amountCents();
                  }
                }
                return b;
              };
          Schedules.Result scheduled =
              Schedules.transform(
                  bills,
                  trn,
                  splitLinks,
                  xferLinks,
                  accountIds,
                  closedIds(a),
                  payeeIds,
                  categoryIds,
                  payments(tx, billOfTxn),
                  cardSpending,
                  loans,
                  loanBalances,
                  cardPaymentTrn,
                  runDate);
          Set<Long> scheduleIds = new HashSet<>();
          scheduled.schedules().forEach(x -> scheduleIds.add(x.id()));
          Map<Long, LocalDate> txnDates = new HashMap<>();
          tx.txns().forEach(x -> txnDates.put(x.id(), x.postedOn()));
          Set<Long> investmentIds = new HashSet<>();
          tx.investments().forEach(x -> investmentIds.add(x.id()));
          return new Transformed(
              fis,
              a,
              cs,
              p,
              tx,
              cls,
              Loyalty.transform(pgm, awd, accountIds),
              trn,
              splitLinks,
              runDate,
              Investments.transform(
                  sec, sp, inv, lot, tx.investments(), accountIds, Investments.DEFAULT_SIGNS),
              BillProfile.profile(bills, stagedIds, excludedIds, allIds, trnDates, runDate),
              scheduled,
              bills,
              billOfTxn,
              xferLinks,
              loans,
              Budgets.transform(bgt, bkt, itm, goal, categoryIds),
              BillLinks.transform(
                  bills, billOfTxn, instOfTxn, scheduleIds, txnDates, investmentIds),
              CardPayments.transform(cardRows, a.accounts(), cardSpending),
              AccountNumbers.decode(acct, scrambledNumbers, AccountNumbers.MARKER_NUMBER));
        });
  }

  private static void write(
      Connection conn,
      Transformed t,
      boolean fullAccountNumbers,
      String extractedAt,
      String sourceSize,
      String sourceMtime,
      String sourceIdentity,
      String sourceFileId)
      throws Exception {
    try (Statement st = conn.createStatement()) {
      for (String sql : schemas()) {
        st.executeUpdate(sql);
      }
      st.execute("PRAGMA foreign_keys = ON");
    }
    conn.setAutoCommit(false);
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA defer_foreign_keys = ON");
    }
    try (PreparedStatement ps =
        conn.prepareStatement("INSERT INTO meta (key, value) VALUES (?, ?)")) {
      String[][] rows = {
        {"schema_version", SCHEMA_VERSION},
        {"extractor_version", Version.VALUE},
        {"extracted_at", extractedAt},
        {"source_size_bytes", sourceSize},
        {"source_mtime", sourceMtime},
        {"source_identity", sourceIdentity},
        {"source_file_id", sourceFileId},
      };
      for (String[] r : rows) {
        if (r[1] == null) {
          continue;
        }
        ps.setString(1, r[0]);
        ps.setString(2, r[1]);
        ps.executeUpdate();
      }
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO institution (id, name, notes, is_hidden) VALUES (?, ?, ?, ?)")) {
      for (Institutions.Institution x : t.institutions().institutions()) {
        ps.setLong(1, x.id());
        ps.setString(2, x.name());
        setText(ps, 3, x.notes());
        ps.setInt(4, x.hidden() ? 1 : 0);
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO account (id, name, kind, opened_on, closed_on,"
                + " opening_balance_cents, related_account_id, src_type, institution_id,"
                + " is_favourite, credit_limit_cents, src_limit_cents, notes, is_paid_in_full,"
                + " statement_day, last_statement_on, src_cpm, account_number_state,"
                + " account_number_last4, account_number_full)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      for (Accounts.Account a : t.accounts().accounts()) {
        ps.setLong(1, a.id());
        ps.setString(2, a.name());
        ps.setString(3, a.kind().sql());
        ps.setString(4, a.openedOn().toString());
        if (a.closedOn() == null) {
          ps.setNull(5, Types.VARCHAR);
        } else {
          ps.setString(5, a.closedOn().toString());
        }
        ps.setLong(6, a.openingCents());
        if (a.relatedId() == null) {
          ps.setNull(7, Types.INTEGER);
        } else {
          ps.setLong(7, a.relatedId());
        }
        ps.setLong(8, a.srcType());
        setLong(ps, 9, a.institutionId());
        ps.setInt(10, a.favourite() ? 1 : 0);
        setLong(ps, 11, a.creditLimitCents());
        setLong(ps, 12, a.srcLimitCents());
        setText(ps, 13, a.comment());
        CardPayments.Card card = t.cardPayments().cards().get(a.id());
        setLong(ps, 14, card.paidInFull() == null ? null : card.paidInFull() ? 1L : 0L);
        setLong(ps, 15, card.statementDay() == null ? null : card.statementDay().longValue());
        setText(ps, 16, card.lastStatementOn() == null ? null : card.lastStatementOn().toString());
        setLong(ps, 17, card.srcCpm());
        AccountNumbers.Number number = t.accountNumbers().byAccount().get(a.id());
        ps.setString(18, number.state().sql());
        setText(ps, 19, number.last4());
        setText(ps, 20, fullAccountNumbers ? number.full() : null);
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO category (id, parent_id, name, kind, is_grouping, is_tax_related, is_hidden,"
                + " expense_type, src_ltype) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      for (Categories.Category c : t.categories().categories()) {
        ps.setLong(1, c.id());
        if (c.parentId() == null) {
          ps.setNull(2, Types.INTEGER);
        } else {
          ps.setLong(2, c.parentId());
        }
        ps.setString(3, c.name());
        ps.setString(4, c.kind().sql());
        ps.setInt(5, c.grouping() ? 1 : 0);
        ps.setInt(6, c.taxRelated() ? 1 : 0);
        ps.setInt(7, c.hidden() ? 1 : 0);
        setText(ps, 8, c.expenseType() == null ? null : c.expenseType().sql());
        setLong(ps, 9, c.srcType());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO payee (id, name, parent_id, is_hidden) VALUES (?, ?, ?, ?)")) {
      for (Payees.Payee p : t.payees().payees()) {
        ps.setLong(1, p.id());
        ps.setString(2, p.name());
        setLong(ps, 3, p.parentId());
        ps.setInt(4, p.hidden() ? 1 : 0);
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO txn (id, account_id, posted_on, number,"
                + " payee_id, memo, amount_cents, transfer_txn_id, cleared_state, is_void, src_flags,"
                + " schedule_id, schedule_occurrence_on, src_bill_iinst)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      int n = 0;
      for (Transactions.Txn x : t.txns().txns()) {
        ps.setLong(1, x.id());
        ps.setLong(2, x.accountId());
        ps.setString(3, x.postedOn().toString());
        setText(ps, 4, x.number());
        setLong(ps, 5, x.payeeId());
        setText(ps, 6, x.memo());
        ps.setLong(7, x.amountCents());
        setLong(ps, 8, x.transferTxnId());
        ps.setString(9, x.clearedState());
        ps.setInt(10, x.isVoid() ? 1 : 0);
        ps.setLong(11, x.srcFlags());
        BillLinks.Link link = t.billLinks().byTxn().get(x.id());
        setLong(ps, 12, link == null ? null : link.scheduleId());
        setText(
            ps,
            13,
            link == null || link.occurrenceOn() == null ? null : link.occurrenceOn().toString());
        setLong(ps, 14, link == null ? null : link.srcIinst());
        ps.addBatch();
        if (++n % 5000 == 0) {
          ps.executeBatch();
        }
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO txn_split (txn_id, split_no, category_id,"
                + " amount_cents, memo) VALUES (?, ?, ?, ?, ?)")) {
      int n = 0;
      for (Transactions.Split x : t.txns().splits()) {
        ps.setLong(1, x.txnId());
        ps.setInt(2, x.splitNo());
        setLong(ps, 3, x.categoryId());
        ps.setLong(4, x.amountCents());
        setText(ps, 5, x.memo());
        ps.addBatch();
        if (++n % 5000 == 0) {
          ps.executeBatch();
        }
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO security (id, name, symbol, kind, is_closed,"
                + " src_type, is_hidden) VALUES (?, ?, ?, ?, 0, ?, ?)")) {
      for (Investments.Security x : t.invest().securities()) {
        ps.setLong(1, x.id());
        ps.setString(2, x.name());
        setText(ps, 3, x.symbol());
        ps.setString(4, x.kind());
        setLong(ps, 5, x.srcType());
        ps.setInt(6, x.hidden() ? 1 : 0);
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO security_price (security_id, as_of, price_micros, source) VALUES (?, ?, ?, ?)")) {
      for (Investments.Price x : t.invest().prices()) {
        ps.setLong(1, x.securityId());
        ps.setString(2, x.asOf().toString());
        ps.setLong(3, x.priceMicros());
        ps.setString(4, x.fromTransaction() ? "transaction" : "list");
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO holding (account_id, security_id, quantity_e6) VALUES (?, ?, ?)")) {
      for (Investments.Holding x : t.invest().holdings()) {
        ps.setLong(1, x.accountId());
        ps.setLong(2, x.securityId());
        ps.setLong(3, x.quantityE6());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    // Every price is staged by now: value each holding exactly, so no view multiplies (issue 237).
    HoldingValues.store(conn);
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO investment_lot (id, account_id, security_id,"
                + " quantity_e6, opened_on, closed_on, src_open_htrn, src_close_htrn, src_open_lot_id, src_type)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      for (Investments.Lot x : t.invest().lots()) {
        ps.setLong(1, x.id());
        ps.setLong(2, x.accountId());
        ps.setLong(3, x.securityId());
        ps.setLong(4, x.quantityE6());
        setText(ps, 5, x.openedOn() == null ? null : x.openedOn().toString());
        setText(ps, 6, x.closedOn() == null ? null : x.closedOn().toString());
        setLong(ps, 7, x.openHtrn());
        setLong(ps, 8, x.closeHtrn());
        setLong(ps, 9, x.openLotId());
        setLong(ps, 10, x.srcType());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO investment_txn (id, account_id, posted_on,"
                + " src_security_id, src_act, amount_cents, payee_id, memo, transfer_txn_id, transfer_investment_id,"
                + " is_void, src_flags, quantity_e6, price_micros, commission_cents, interest_cents, src_lot_type)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      for (Transactions.InvestmentTxn x : t.txns().investments()) {
        ps.setLong(1, x.id());
        ps.setLong(2, x.accountId());
        ps.setString(3, x.postedOn().toString());
        setLong(ps, 4, x.securityId());
        setLong(ps, 5, x.act());
        ps.setLong(6, x.amountCents());
        setLong(ps, 7, x.payeeId());
        setText(ps, 8, x.memo());
        setLong(ps, 9, x.transferTxnId());
        setLong(ps, 10, x.transferInvestmentId());
        ps.setInt(11, x.isVoid() ? 1 : 0);
        ps.setLong(12, x.srcFlags());
        Investments.Detail d = t.invest().details().get(x.id());
        setLong(ps, 13, d == null ? null : d.quantityE6());
        setLong(ps, 14, d == null ? null : d.priceMicros());
        setLong(ps, 15, d == null ? null : d.commissionCents());
        setLong(ps, 16, d == null ? null : d.interestCents());
        setLong(ps, 17, d == null ? null : d.lott());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO schedule (id, account_id, transfer_account_id,"
                + " payee_id, memo, amount_cents, frequency, interval_count, month_day, month_day_2, start_on,"
                + " next_due_on, end_on, max_occurrences, occurrences_done, auto_enter, is_active, src_frq,"
                + " src_frq_inst, amount_method, estimate_count, src_est_inst, src_cc_pmt, auto_enter_days)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      for (Schedules.Schedule x : t.schedules().schedules()) {
        ps.setLong(1, x.id());
        setLong(ps, 2, x.accountId());
        setLong(ps, 3, x.transferAccountId());
        setLong(ps, 4, x.payeeId());
        setText(ps, 5, x.memo());
        ps.setLong(6, x.amountCents());
        ps.setString(7, x.frequency());
        ps.setInt(8, x.intervalCount());
        setLong(ps, 9, x.monthDay() == null ? null : x.monthDay().longValue());
        setLong(ps, 10, x.monthDay2() == null ? null : x.monthDay2().longValue());
        ps.setString(11, x.startOn().toString());
        ps.setString(12, x.nextDueOn().toString());
        setText(ps, 13, x.endOn() == null ? null : x.endOn().toString());
        setLong(ps, 14, x.maxOccurrences() == null ? null : x.maxOccurrences().longValue());
        ps.setInt(15, x.occurrencesDone());
        ps.setInt(16, x.autoEnter() ? 1 : 0);
        ps.setInt(17, x.active() ? 1 : 0);
        setLong(ps, 18, x.srcFrq());
        if (x.srcFrqInst() == null) {
          ps.setNull(19, Types.REAL);
        } else {
          ps.setDouble(19, x.srcFrqInst());
        }
        ps.setString(20, x.amountMethod());
        setLong(ps, 21, x.estimateCount() == null ? null : x.estimateCount().longValue());
        setLong(ps, 22, x.srcEstInst());
        setLong(ps, 23, x.srcCcPmt());
        ps.setInt(24, x.autoEnterDays());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    writeBudgets(conn, t.budgets());
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO loan (account_id, annual_rate_e6,"
                + " payment_cents, balloon_cents, payment_count, interest_category_id) VALUES (?, ?, ?, ?, ?, ?)")) {
      for (Loans.Loan x : t.loans().values()) {
        ps.setLong(1, x.accountId());
        setLong(ps, 2, x.rateE6());
        setLong(ps, 3, x.paymentCents());
        setLong(ps, 4, x.balloonCents());
        setLong(ps, 5, x.paymentCount());
        setLong(ps, 6, x.interestCategoryId());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO schedule_split (schedule_id, split_no,"
                + " category_id, amount_cents, memo, transfer_account_id)"
                + " VALUES (?, ?, ?, ?, ?, ?)")) {
      for (Schedules.Split x : t.schedules().splits()) {
        ps.setLong(1, x.scheduleId());
        ps.setInt(2, x.splitNo());
        setLong(ps, 3, x.categoryId());
        ps.setLong(4, x.amountCents());
        setText(ps, 5, x.memo());
        setLong(ps, 6, x.transferAccountId());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO classification (id, name, src_fld, slot, src_ctid) VALUES (?, ?, ?, ?, ?)")) {
      for (Classifications.Classification x : t.classes().classifications()) {
        ps.setLong(1, x.id());
        ps.setString(2, x.name());
        setLong(ps, 3, x.srcFld());
        setLong(ps, 4, x.slot());
        setLong(ps, 5, x.srcCtid());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO classification_value (id, classification_id, name, parent_id)"
                + " VALUES (?, ?, ?, ?)")) {
      for (Classifications.Value x : t.classes().values()) {
        ps.setLong(1, x.id());
        setLong(ps, 2, x.classificationId());
        ps.setString(3, x.name());
        setLong(ps, 4, x.parentId());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO txn_classification (txn_id, slot, value_id) VALUES (?, ?, ?)")) {
      for (Transactions.TxnClassification x : t.txns().classifications()) {
        ps.setLong(1, x.txnId());
        ps.setInt(2, x.slot());
        ps.setLong(3, x.valueId());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO txn_split_classification (txn_id, split_no, slot, value_id) VALUES (?, ?, ?, ?)")) {
      for (Transactions.SplitClassification x : t.txns().splitClassifications()) {
        ps.setLong(1, x.txnId());
        ps.setInt(2, x.splitNo());
        ps.setInt(3, x.slot());
        ps.setLong(4, x.valueId());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO split_transfer (txn_id, split_no, transfer_txn_id) VALUES (?, ?, ?)")) {
      for (Transactions.SplitTransfer x : t.txns().splitTransfers()) {
        ps.setLong(1, x.txnId());
        ps.setInt(2, x.splitNo());
        ps.setLong(3, x.transferTxnId());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO loyalty_program (id, name, is_closed, memo,"
                + " url, src_type, src_unit, src_period_expire) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
      for (Loyalty.Program x : t.loyalty().programs()) {
        ps.setLong(1, x.id());
        ps.setString(2, x.name());
        ps.setInt(3, x.closed() ? 1 : 0);
        setText(ps, 4, x.memo());
        setText(ps, 5, x.url());
        setLong(ps, 6, x.srcType());
        setLong(ps, 7, x.srcUnit());
        if (x.srcPeriodExpire() == null) {
          ps.setNull(8, Types.REAL);
        } else {
          ps.setDouble(8, x.srcPeriodExpire());
        }
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO loyalty_award (id, program_id, account_id,"
                + " awarded_on, units_e6, memo, expires_on, expire_entered, src_type)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      for (Loyalty.Award x : t.loyalty().awards()) {
        ps.setLong(1, x.id());
        ps.setLong(2, x.programId());
        setLong(ps, 3, x.accountId());
        ps.setString(4, x.awardedOn().toString());
        ps.setLong(5, x.unitsE6());
        setText(ps, 6, x.memo());
        setText(ps, 7, x.expiresOn() == null ? null : x.expiresOn().toString());
        ps.setInt(8, x.expireEntered() ? 1 : 0);
        setLong(ps, 9, x.srcType());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    conn.commit();
    conn.setAutoCommit(true);
  }

  private Summary check(Connection conn, Transformed t) throws SQLException {
    int mismatches = 0;
    Institutions.Result fi = t.institutions();
    mismatches +=
        entity(
            conn, Entity.INSTITUTION, "institution", fi.sourceRows(), fi.institutions().size(), 0);
    mismatches +=
        entity(
            conn,
            Entity.ACCOUNT,
            "account",
            t.accounts().sourceRows(),
            t.accounts().accounts().size(),
            t.accounts().skipped());
    mismatches +=
        entity(
            conn,
            Entity.CATEGORY,
            "category",
            t.categories().sourceRows(),
            t.categories().categories().size(),
            t.categories().skipped());
    mismatches +=
        entity(conn, Entity.PAYEE, "payee", t.payees().sourceRows(), t.payees().payees().size(), 0);
    Transactions.Result x = t.txns();
    mismatches +=
        entity(
            conn,
            Entity.TXN,
            "txn",
            x.sourceRows(),
            x.txns().size(),
            x.splitChildren() + x.skipped() + x.investments().size());
    mismatches +=
        entity(
            conn,
            Entity.INVESTMENT_TXN,
            "investment_txn",
            x.investments().size(),
            x.investments().size(),
            0);
    Budgets.Result bu = t.budgets();
    mismatches +=
        entity(conn, Entity.BUDGET, "budget", bu.budgets().size(), bu.budgets().size(), 0);
    mismatches +=
        entity(
            conn,
            Entity.BUDGET_GROUP,
            "budget_group",
            bu.groups().size() + bu.groupsSkipped(),
            bu.groups().size(),
            bu.groupsSkipped());
    mismatches +=
        entity(
            conn,
            Entity.BUDGET_ITEM,
            "budget_item",
            bu.items().size() + bu.itemsSkipped(),
            bu.items().size(),
            bu.itemsSkipped());
    mismatches +=
        entity(
            conn,
            Entity.BUDGET_ITEM_MONTH,
            "budget_item_month",
            bu.months().size(),
            bu.months().size(),
            0);
    mismatches +=
        entity(conn, Entity.SAVINGS_GOAL, "savings_goal", bu.goals().size(), bu.goals().size(), 0);
    Schedules.Result sc = t.schedules();
    mismatches +=
        entity(conn, Entity.SCHEDULE, "schedule", sc.heads(), sc.schedules().size(), sc.skipped());
    mismatches +=
        entity(
            conn,
            Entity.SCHEDULE_SPLIT,
            "schedule_split",
            sc.splits().size(),
            sc.splits().size(),
            0);
    Investments.Result iv = t.invest();
    mismatches +=
        entityCount(
            conn,
            Entity.INVESTMENT_DETAIL,
            "SELECT COUNT(*) FROM investment_txn"
                + " WHERE quantity_e6 IS NOT NULL OR price_micros IS NOT NULL OR commission_cents IS NOT NULL"
                + " OR interest_cents IS NOT NULL OR src_lot_type IS NOT NULL",
            iv.detailRows(),
            iv.detailsAttached(),
            iv.detailRows() - iv.detailsAttached());
    mismatches +=
        entity(
            conn, Entity.SECURITY, "security", iv.securities().size(), iv.securities().size(), 0);
    mismatches +=
        entity(
            conn,
            Entity.SECURITY_PRICE,
            "security_price",
            iv.priceRows(),
            iv.prices().size(),
            iv.priceRows() - iv.prices().size());
    mismatches +=
        entity(
            conn,
            Entity.HOLDING,
            "holding",
            iv.holdings().size() + iv.negativeHoldings().size(),
            iv.holdings().size(),
            iv.negativeHoldings().size());
    mismatches +=
        entity(
            conn,
            Entity.INVESTMENT_LOT,
            "investment_lot",
            iv.lotRows(),
            iv.lots().size(),
            iv.lotsSkipped());
    mismatches +=
        entity(conn, Entity.TXN_SPLIT, "txn_split", x.splits().size(), x.splits().size(), 0);
    Classifications.Result cl = t.classes();
    mismatches +=
        entity(
            conn,
            Entity.CLASSIFICATION,
            "classification",
            cl.sourceRows(),
            cl.classifications().size(),
            0);
    mismatches +=
        entity(
            conn,
            Entity.CLASSIFICATION_VALUE,
            "classification_value",
            t.categories().classValues().size(),
            cl.values().size(),
            0);
    mismatches +=
        entity(
            conn,
            Entity.TXN_CLASSIFICATION,
            "txn_classification",
            x.classifications().size(),
            x.classifications().size(),
            0);
    mismatches +=
        entity(
            conn,
            Entity.TXN_SPLIT_CLASSIFICATION,
            "txn_split_classification",
            x.splitClassifications().size(),
            x.splitClassifications().size(),
            0);
    mismatches +=
        entity(
            conn,
            Entity.SPLIT_TRANSFER,
            "split_transfer",
            x.splitTransfers().size(),
            x.splitTransfers().size(),
            0);
    Loyalty.Result ly = t.loyalty();
    mismatches +=
        entity(
            conn,
            Entity.LOYALTY_PROGRAM,
            "loyalty_program",
            ly.programRows(),
            ly.programs().size(),
            0);
    mismatches +=
        entity(
            conn,
            Entity.LOYALTY_AWARD,
            "loyalty_award",
            ly.awardRows(),
            ly.awards().size(),
            ly.awardsSkipped());

    int failed = 0;
    failed += pragmaCheck(conn, "foreign_key_check", "PRAGMA foreign_key_check", false);
    failed += pragmaCheck(conn, "integrity_check", "PRAGMA integrity_check", true);
    List<String> views = new ArrayList<>();
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT name FROM sqlite_master WHERE type = 'view' AND name LIKE 'v\\_chk\\_%' ESCAPE '\\'"
                    + " ORDER BY name")) {
      while (rs.next()) {
        views.add(rs.getString(1));
      }
    }
    for (String v : views) {
      List<Long> ids = new ArrayList<>();
      long rows = 0;
      try (Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery("SELECT * FROM " + RawReader.quote(v))) {
        while (rs.next()) {
          rows++;
          if (ids.size() < MAX_CHECK_IDS) {
            ids.add(rs.getLong(1));
          }
        }
      }
      Ident check = Ident.of(v, 0);
      log.event(Code.STAGE_CHECK).with(Field.CHECK, check).with(Field.ROWS, rows).emit();
      for (Long id : ids) {
        log.event(Code.STAGE_CHECK_ROW).with(Field.CHECK, check).with(Field.ID, id).emit();
      }
      if (rows > 0) {
        failed++;
      }
    }
    Result result = mismatches == 0 && failed == 0 ? Result.PASS : Result.FAIL;
    log.event(Code.STAGE_VERIFIED)
        .with(Field.MISMATCHES, mismatches)
        .with(Field.CHECKS_FAILED, failed)
        .with(Field.RESULT, result)
        .emit();
    return new Summary(result, mismatches, failed);
  }

  private int entity(
      Connection conn, Entity entity, String table, int source, int staged, int skipped)
      throws SQLException {
    return entityCount(conn, entity, "SELECT COUNT(*) FROM " + table, source, staged, skipped);
  }

  private int entityCount(
      Connection conn, Entity entity, String countSql, int source, int staged, int skipped)
      throws SQLException {
    long inDb;
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(countSql)) {
      rs.next();
      inDb = rs.getLong(1);
    }
    boolean match = source == staged + skipped && staged == inDb;
    log.event(Code.STAGE_ENTITY)
        .with(Field.ENTITY, entity)
        .with(Field.ROWS_SOURCE, source)
        .with(Field.ROWS_STAGED, inDb)
        .with(Field.ROWS_SKIPPED, skipped)
        .with(Field.MATCH, match)
        .emit();
    return match ? 0 : 1;
  }

  /**
   * Logs a PRAGMA check's offending row count. {@code okRow}: the pragma returns a single "ok" row
   * when clean.
   */
  private int pragmaCheck(Connection conn, String name, String sql, boolean okRow)
      throws SQLException {
    long rows = 0;
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        if (!(okRow && "ok".equals(rs.getString(1)))) {
          rows++;
        }
      }
    }
    log.event(Code.STAGE_CHECK).with(Field.CHECK, Ident.of(name, 0)).with(Field.ROWS, rows).emit();
    return rows > 0 ? 1 : 0;
  }

  /**
   * The account's name as Money has it: staging adds " (n)" to a repeated name, but a check input
   * exported from Money carries the original, so repeated names must stay repeated to be reported
   * as ambiguous.
   */
  static String sourceName(Accounts.Account a) {
    return a.notes().contains(Adjustment.NAME_DUPLICATE_RENAMED)
        ? a.name().replaceFirst(" \\(\\d+\\)$", "")
        : a.name();
  }

  /** Logs the input lines a balance or value check could not use, by line number only. */
  private void logInputLines(BalanceCheck.Outcome o) {
    for (Integer line : o.badLines()) {
      log.event(Code.STAGE_BALANCE_INPUT_BAD).with(Field.LINE, line).emit();
    }
    for (Integer line : o.unmatchedLineNumbers()) {
      log.event(Code.STAGE_BALANCE_INPUT_UNMATCHED).with(Field.LINE, line).emit();
    }
    for (Integer line : o.ambiguousLineNumbers()) {
      log.event(Code.STAGE_BALANCE_INPUT_AMBIGUOUS).with(Field.LINE, line).emit();
    }
  }

  /**
   * Staged balances, compared with the user's input file if present. Logs ids, pass/fail and digit
   * counts only.
   */
  private BalanceCheck.Outcome balances(Connection conn, Transformed t, Path privateDir)
      throws Exception {
    Map<Long, Long> staged = new LinkedHashMap<>();
    Map<Long, Long> unpricedAccounts = new TreeMap<>();
    Map<Long, HoldingValues.Account> holdings = HoldingValues.read(conn);
    try (Statement st = conn.createStatement();
        // Money's balance of an investment account is its own cash plus its holdings at the
        // latest price; its linked cash account is listed as an account of its own (issue 234).
        ResultSet rs =
            st.executeQuery(
                "SELECT b.account_id, b.balance_cents, a.kind = 'investment'"
                    + " FROM v_account_balance b JOIN account a ON a.id = b.account_id"
                    + " ORDER BY b.account_id")) {
      while (rs.next()) {
        long id = rs.getLong(1);
        long cents = rs.getLong(2);
        HoldingValues.Account h = rs.getBoolean(3) ? holdings.get(id) : null;
        Long balance = h == null ? Long.valueOf(cents) : h.withCash(cents);
        if (balance == null) {
          // A holding without a usable value: the account's balance is unknown, not the priced
          // part.
          unpricedAccounts.put(id, (long) Math.max(1, h.unpriced()));
          continue;
        }
        staged.put(id, balance);
      }
    }
    Map<Long, String> names = new HashMap<>();
    Map<Long, String> stagedNames = new HashMap<>();
    Map<Long, AccountKind> kinds = new HashMap<>();
    t.accounts()
        .accounts()
        .forEach(
            a -> {
              names.put(a.id(), sourceName(a));
              stagedNames.put(a.id(), a.name());
              kinds.put(a.id(), a.kind());
            });
    BalanceCheck.Outcome o = BalanceCheck.run(privateDir, staged, names, stagedNames, log);
    // Logged and reported with or without check input: the account's balance is unknown.
    lastUnvaluedBalances = unpricedAccounts;
    unpricedAccounts.forEach(
        (id, n) ->
            log.event(Code.STAGE_BALANCE_UNPRICED).with(Field.ID, id).with(Field.COUNT, n).emit());
    if (!o.inputPresent()) {
      log.event(Code.STAGE_BALANCE_NO_INPUT).with(Field.COUNT, staged.size()).emit();
      return o;
    }
    logInputLines(o);
    Map<Long, Map<BalanceComponents.Key, BalanceComponents.Sum>> comps =
        BalanceComponents.compute(t.trnRows(), t.splitLinks(), t.txns(), t.runDate(), openings(t));
    for (BalanceCheck.Line l : o.byAccount().values()) {
      if (l.moneyCents() == null) {
        continue;
      }
      long diff = l.diff();
      log.event(Code.STAGE_BALANCE)
          .with(Field.ID, l.accountId())
          .with(Field.KIND, kinds.get(l.accountId()))
          .with(Field.MATCH, diff == 0)
          .with(Field.DIFF_SIGN, Sign.of(diff))
          .with(Field.DIFF_DIGITS, BalanceCheck.digits(diff))
          .emit();
      if (diff == 0) {
        continue;
      }
      for (Map.Entry<BalanceComponents.Key, BalanceComponents.Sum> e :
          comps.getOrDefault(l.accountId(), Map.of()).entrySet()) {
        Log.Event ev =
            log.event(Code.STAGE_BALANCE_COMPONENT)
                .with(Field.ID, l.accountId())
                .with(Field.COMPONENT, e.getKey().component())
                .with(Field.COUNT, e.getValue().count)
                .with(Field.EXPLAINS, BalanceComponents.explains(e.getKey(), e.getValue(), diff));
        if (e.getKey().bit() >= 0) {
          ev.with(Field.BIT, e.getKey().bit());
        }
        ev.emit();
      }
    }
    lastComponents = comps;

    // Searches: investment activity-code rule, and single rows behind the remaining differences.
    List<BalanceComponents.RowView> views =
        BalanceComponents.rowViews(t.trnRows(), t.splitLinks(), t.txns());
    Map<Long, Long> invDiffs = new TreeMap<>();
    Map<Long, Long> otherDiffs = new TreeMap<>();
    for (BalanceCheck.Line l : o.byAccount().values()) {
      if (l.moneyCents() != null) {
        (kinds.get(l.accountId()) == AccountKind.INVESTMENT ? invDiffs : otherDiffs)
            .put(l.accountId(), l.diff());
      }
    }
    Map<Long, Map<Long, Integer>> actCounts = BalanceSearch.actCounts(views);
    invDiffs.forEach(
        (id, d) -> {
          if (d != 0) {
            actCounts
                .getOrDefault(id, Map.of())
                .forEach(
                    (act, n) ->
                        log.event(Code.STAGE_ACT_COUNT)
                            .with(Field.ID, id)
                            .with(Field.SRC_TYPE, act)
                            .with(Field.COUNT, n)
                            .emit());
          }
        });
    Map<Long, Long> compared = new TreeMap<>(otherDiffs);
    compared.putAll(invDiffs);
    lastActRules = BalanceSearch.actRules(compared, BalanceSearch.actSums(views), 3);
    int rank = 0;
    for (BalanceSearch.ActRule r : lastActRules) {
      rank++;
      log.event(Code.STAGE_ACT_RULE)
          .with(Field.RANK, rank)
          .with(Field.EXPLAINED, r.explainedAccounts().size())
          .with(Field.DIFFERING, r.differing())
          .emit();
      for (Long c : r.acts()) {
        log.event(Code.STAGE_ACT_RULE_CODE).with(Field.RANK, rank).with(Field.SRC_TYPE, c).emit();
      }
      for (Long a : r.explainedAccounts()) {
        log.event(Code.STAGE_ACT_RULE_ACCOUNT).with(Field.RANK, rank).with(Field.ID, a).emit();
      }
    }
    Map<Long, Long> allDiffs = new TreeMap<>(otherDiffs);
    allDiffs.putAll(invDiffs);
    lastCandidates = BalanceSearch.singleRows(allDiffs, views);
    for (BalanceSearch.RowCandidate c : lastCandidates) {
      log.event(Code.STAGE_ROW_CANDIDATE)
          .with(Field.ID, c.accountId())
          .with(Field.TXN_ID, c.row().htrn())
          .with(Field.COMPONENT, c.row().component())
          .with(Field.EXPLAINS, c.explains())
          .emit();
    }
    lastScheduleCandidates =
        BalanceSearch.dueSchedules(
            allDiffs, BalanceSearch.due(t.schedules().schedules(), t.runDate()));
    for (BalanceSearch.ScheduleCandidate c : lastScheduleCandidates) {
      log.event(Code.STAGE_SCHEDULE_CANDIDATE)
          .with(Field.ID, c.accountId())
          .with(Field.SCHEDULE_ID, c.scheduleId())
          .emit();
    }
    // An investment account with an unpriced holding was not compared: never a pass.
    log.event(Code.STAGE_BALANCE_SUMMARY)
        .with(Field.COMPARED, o.compared())
        .with(Field.MISMATCHES, o.mismatches())
        .with(Field.NOT_IN_INPUT, o.notInInput())
        .with(Field.INPUT_UNMATCHED, o.unmatchedLines())
        .with(
            Field.RESULT,
            o.mismatches() == 0 && o.inputClean() && unpricedAccounts.isEmpty()
                ? Result.PASS
                : Result.FAIL)
        .emit();
    return o;
  }

  /**
   * Investment checks: account values against money-values.csv, the quantity-rule search, and lots
   * vs holdings.
   */
  private void values(Connection conn, Transformed t, Path privateDir) throws Exception {
    Investments.Result iv = t.invest();
    for (Map.Entry<Long, Integer> e : iv.typeCounts().entrySet()) {
      log.event(Code.STAGE_CODE_COUNT)
          .with(Field.ENTITY, Entity.SECURITY)
          .with(Field.COLUMN, Ident.of("sct", 0))
          .with(Field.SRC_TYPE, e.getKey())
          .with(Field.COUNT, e.getValue())
          .emit();
    }
    logAdjustments(Entity.HOLDING, iv.tally());
    for (Investments.Holding h : iv.negativeHoldings()) {
      log.event(Code.STAGE_HOLDING_NEGATIVE)
          .with(Field.ID, h.accountId())
          .with(Field.SECURITY_ID, h.securityId())
          .emit();
    }

    // Lots: open lots per account and security against the computed holding.
    Map<String, Long> lotQty = new TreeMap<>();
    for (Investments.Lot l : iv.lots()) {
      if (l.open()) {
        lotQty.merge(l.accountId() + ":" + l.securityId(), l.quantityE6(), Long::sum);
      }
    }
    Map<String, Long> heldQty = new TreeMap<>();
    iv.holdings().forEach(h -> heldQty.put(h.accountId() + ":" + h.securityId(), h.quantityE6()));
    Set<Long> lotAccounts = new HashSet<>();
    iv.lots().forEach(l -> lotAccounts.add(l.accountId()));
    Set<String> keys = new java.util.TreeSet<>(lotQty.keySet());
    heldQty.keySet().stream()
        .filter(k -> lotAccounts.contains(Long.parseLong(k.split(":")[0])))
        .forEach(keys::add);
    for (String k : keys) {
      String[] parts = k.split(":");
      log.event(Code.STAGE_LOT_CHECK)
          .with(Field.ID, Long.parseLong(parts[0]))
          .with(Field.SECURITY_ID, Long.parseLong(parts[1]))
          .with(Field.MATCH, lotQty.getOrDefault(k, 0L).equals(heldQty.getOrDefault(k, 0L)))
          .emit();
    }

    // Values.
    Map<Long, Long> staged = new LinkedHashMap<>();
    Map<Long, Long> cash = new HashMap<>();
    // Holdings are the exact values HoldingValues.store put on each holding, summed in Java, and
    // cash is read without v_account_value, whose sums can overflow in SQL.
    Map<Long, HoldingValues.Account> holdings = HoldingValues.read(conn);
    Map<Long, Long> unvaluedAccounts = new TreeMap<>();
    for (Map.Entry<Long, Long> e : HoldingValues.cash(conn).entrySet()) {
      long id = e.getKey();
      Long c = e.getValue();
      HoldingValues.Account h = holdings.get(id);
      Long value = c == null ? null : h == null ? c : h.withCash(c);
      if (c != null) {
        cash.put(id, c);
      }
      if (value == null) {
        // An account with no usable value (a holding with no price, or too large for cents) was
        // not checked: the value check cannot pass.
        long n = h == null ? 1 : Math.max(1, h.unpriced());
        unvaluedAccounts.put(id, n);
        log.event(Code.STAGE_VALUE_UNPRICED).with(Field.ID, id).with(Field.COUNT, n).emit();
      } else {
        staged.put(id, value);
      }
    }
    lastUnvaluedValues = unvaluedAccounts;
    // lastValueCents = staged;
    Map<Long, String> names = new HashMap<>();
    Map<Long, String> stagedNames = new HashMap<>();
    Map<Long, AccountKind> kinds = new HashMap<>();
    t.accounts()
        .accounts()
        .forEach(
            a -> {
              names.put(a.id(), sourceName(a));
              stagedNames.put(a.id(), a.name());
              kinds.put(a.id(), a.kind());
            });
    BalanceCheck.Outcome o =
        BalanceCheck.run(
            privateDir,
            ValueCheck.FILE_NAME,
            CheckInput.Which.VALUES,
            staged,
            names,
            stagedNames,
            log);
    lastValues = o;
    if (!o.inputPresent()) {
      log.event(Code.STAGE_VALUE_NO_INPUT).with(Field.COUNT, staged.size()).emit();
      return;
    }
    logInputLines(o);
    Map<Long, Long> money = new TreeMap<>();
    for (BalanceCheck.Line l : o.byAccount().values()) {
      if (l.moneyCents() == null) {
        continue;
      }
      money.put(l.accountId(), l.moneyCents());
      long diff = l.diff();
      Log.Event ev =
          log.event(Code.STAGE_VALUE)
              .with(Field.ID, l.accountId())
              .with(Field.KIND, kinds.get(l.accountId()))
              .with(Field.MATCH, diff == 0)
              .with(Field.DIFF_SIGN, Sign.of(diff))
              .with(Field.DIFF_DIGITS, BalanceCheck.digits(diff));
      ev.emit();
    }
    // A file that yields no account at all has not been checked, and an account with no usable
    // value (named in the input or not) is unchecked: never report either as a pass.
    log.event(Code.STAGE_VALUE_SUMMARY)
        .with(Field.COMPARED, o.compared())
        .with(Field.MISMATCHES, o.mismatches())
        .with(Field.NOT_IN_INPUT, o.notInInput())
        .with(Field.INPUT_UNMATCHED, o.unmatchedLines())
        .with(
            Field.RESULT,
            o.compared() > 0 && o.mismatches() == 0 && o.inputClean() && unvaluedAccounts.isEmpty()
                ? Result.PASS
                : Result.FAIL)
        .emit();

    // Structure of each account whose value differs.
    Map<Long, Long> latest =
        ValueSearch.latestPrices(
            iv.prices(), Map.of(), Map.of(), ValueSearch.PriceSource.PRICE_LIST);
    Map<Long, Map<Long, Long>> held =
        Investments.holdings(iv.quantities(), Investments.DEFAULT_SIGNS);
    for (BalanceCheck.Line l : o.byAccount().values()) {
      if (l.moneyCents() == null || l.diff() == 0) {
        continue;
      }
      Set<Long> secs = new java.util.TreeSet<>();
      iv.quantities().keySet().stream()
          .filter(k -> k.accountId() == l.accountId())
          .forEach(k -> secs.add(k.securityId()));
      for (Long secId : secs) {
        long q = held.getOrDefault(l.accountId(), Map.of()).getOrDefault(secId, 0L);
        log.event(Code.STAGE_VALUE_SECURITY)
            .with(Field.ID, l.accountId())
            .with(Field.SECURITY_ID, secId)
            .with(Field.SRC_TYPE, iv.securityTypes().getOrDefault(secId, -1L))
            .with(Field.QTY_SIGN, Sign.of(q))
            .with(Field.QTY_DIGITS, BalanceCheck.digits(Math.abs(q) / 1_000_000))
            .with(Field.PRICED, latest.containsKey(secId))
            .emit();
        iv.quantityCounts()
            .forEach(
                (k, n) -> {
                  if (k.accountId() == l.accountId() && k.securityId() == secId) {
                    log.event(Code.STAGE_VALUE_ACT)
                        .with(Field.ID, k.accountId())
                        .with(Field.SECURITY_ID, secId)
                        .with(Field.SRC_TYPE, k.act())
                        .with(Field.COUNT, n)
                        .emit();
                  }
                });
      }
    }

    lastQtyRules =
        ValueSearch.search(
            iv.quantities(),
            money,
            cash,
            iv.prices(),
            iv.txnPriceDates(),
            iv.txnPrices(),
            Investments.DEFAULT_SIGNS,
            iv.securityTypes(),
            3);
    int rank = 0;
    for (ValueSearch.Rule r : lastQtyRules) {
      log.event(Code.STAGE_QTY_RULE)
          .with(Field.RANK, rank)
          .with(Field.IS_DEFAULT, r.isDefault())
          .with(Field.PRICE_SOURCE, r.prices())
          .with(Field.EXPLAINED, r.matchedAccounts().size())
          .with(Field.COMPARED, r.compared())
          .emit();
      for (Map.Entry<Long, Integer> c : r.signs().entrySet()) {
        log.event(Code.STAGE_QTY_RULE_CODE)
            .with(Field.RANK, rank)
            .with(Field.SRC_TYPE, c.getKey())
            .with(Field.EFFECT, Effect.of(c.getValue()))
            .emit();
      }
      for (Long a : r.matchedAccounts()) {
        log.event(Code.STAGE_QTY_RULE_ACCOUNT).with(Field.RANK, rank).with(Field.ID, a).emit();
      }
      for (Long type : r.per100Types()) {
        log.event(Code.STAGE_QTY_RULE_PER100)
            .with(Field.RANK, rank)
            .with(Field.SRC_TYPE, type)
            .emit();
      }
      rank++;
    }
  }

  /**
   * Candidate next-date and amount rules against private/money-schedules.csv. Logs ids, rules and
   * matches only.
   */
  private void scheduleCheck(Transformed t, Path privateDir, Path rawFile) throws Exception {
    List<Integer> bad = new ArrayList<>();
    Map<Long, String> payeeNames = new HashMap<>();
    t.payees().payees().forEach(p -> payeeNames.put(p.id(), p.name()));
    List<ScheduleCheck.Staged> reportSchedules =
        t.schedules().schedules().stream()
            .map(
                s ->
                    new ScheduleCheck.Staged(
                        s.id(),
                        s.nextDueOn(),
                        s.frequency(),
                        s.intervalCount(),
                        s.payeeId() == null ? null : payeeNames.get(s.payeeId()),
                        s.amountCents()))
            .toList();
    ScheduleCheck.ReportMatch reportMatch = new ScheduleCheck.ReportMatch();
    List<ScheduleCheck.Expected> expected =
        ScheduleCheck.read(privateDir, t.runDate(), bad, log, reportSchedules, reportMatch);
    if (expected == null) {
      log.event(Code.STAGE_SCHEDULE_CHECK_NO_INPUT)
          .with(Field.COUNT, t.schedules().schedules().size())
          .emit();
      return;
    }
    for (Integer line : bad) {
      log.event(Code.STAGE_BALANCE_INPUT_BAD).with(Field.LINE, line).emit();
    }
    if (reportMatch.report()) {
      reportMatch
          .misses()
          .forEach(
              (line, miss) ->
                  log.event(Code.STAGE_SCHEDULE_REPORT_LINE)
                      .with(Field.LINE, line)
                      .with(Field.MISS, miss)
                      .emit());
      for (ScheduleCheck.Miss miss : ScheduleCheck.Miss.values()) {
        long n = reportMatch.misses().values().stream().filter(m -> m == miss).count();
        if (n > 0) {
          log.event(Code.STAGE_SCHEDULE_REPORT_MISS)
              .with(Field.MISS, miss)
              .with(Field.COUNT, n)
              .emit();
        }
      }
      if (reportMatch.paired() > 0) {
        log.event(Code.STAGE_SCHEDULE_REPORT_PAIRED).with(Field.COUNT, reportMatch.paired()).emit();
      }
      log.event(Code.STAGE_SCHEDULE_REPORT)
          .with(Field.COMPARED, reportMatch.bills())
          .with(Field.EXPLAINED, reportMatch.matched())
          .with(Field.DIFFERING, reportMatch.misses().size())
          .emit();
    }
    Map<Long, Transactions.Row> trnById = new HashMap<>();
    t.trnRows().forEach(r -> trnById.put(r.htrn(), r));
    List<ScheduleCheck.Payment> payments = payments(t.txns(), t.billOfTxn());
    lastScheduleCheck =
        ScheduleCheck.evaluate(
            expected, t.bills(), trnById, payments, t.splitLinks(), t.xferLinks(), bad);
    // STAGED is what staging actually produced, not a re-derivation; a schedule not staged has
    // none.
    Set<Long> stagedSchedules = new HashSet<>();
    t.schedules().schedules().forEach(s -> stagedSchedules.add(s.id()));
    lastScheduleCheck
        .dates()
        .forEach(
            (id, m) -> {
              if (!stagedSchedules.contains(id)) {
                m.remove(ScheduleCheck.DateRule.STAGED);
              }
            });
    lastScheduleCheck
        .amounts()
        .forEach(
            (id, m) -> {
              if (!stagedSchedules.contains(id)) {
                m.remove(ScheduleCheck.AmountRule.STAGED);
              }
            });
    for (Schedules.Schedule s : t.schedules().schedules()) {
      if (lastScheduleCheck.dates().containsKey(s.id())) {
        lastScheduleCheck.dates().get(s.id()).put(ScheduleCheck.DateRule.STAGED, s.nextDueOn());
      }
      if (lastScheduleCheck.amounts().containsKey(s.id())) {
        lastScheduleCheck
            .amounts()
            .get(s.id())
            .put(ScheduleCheck.AmountRule.STAGED, s.amountCents());
      }
    }
    Map<ScheduleCheck.DateRule, Integer> dateHits =
        new java.util.EnumMap<>(ScheduleCheck.DateRule.class);
    Map<ScheduleCheck.AmountRule, Integer> amountHits =
        new java.util.EnumMap<>(ScheduleCheck.AmountRule.class);
    int withAmount = 0;
    Map<ScheduleCheck.Expected, ScheduleCheck.EstimateInputs> mismatched =
        new java.util.LinkedHashMap<>();
    for (ScheduleCheck.Expected e : expected) {
      Map<ScheduleCheck.DateRule, LocalDate> d =
          lastScheduleCheck.dates().getOrDefault(e.id(), Map.of());
      for (ScheduleCheck.DateRule rule : ScheduleCheck.DateRule.values()) {
        boolean m = e.date().equals(d.get(rule));
        if (m) {
          dateHits.merge(rule, 1, Integer::sum);
        }
        log.event(Code.STAGE_SCHEDULE_DATE)
            .with(Field.ID, e.id())
            .with(Field.DATE_RULE, rule)
            .with(Field.MATCH, m)
            .emit();
      }
      if (e.cents() != null) {
        withAmount++;
        Map<ScheduleCheck.AmountRule, Long> a =
            lastScheduleCheck.amounts().getOrDefault(e.id(), Map.of());
        for (ScheduleCheck.AmountRule rule : ScheduleCheck.AmountRule.values()) {
          Long v = a.get(rule);
          boolean m = v != null && Math.abs(v) == Math.abs(e.cents());
          if (m) {
            amountHits.merge(rule, 1, Integer::sum);
          }
          log.event(Code.STAGE_SCHEDULE_AMOUNT)
              .with(Field.ID, e.id())
              .with(Field.AMOUNT_RULE, rule)
              .with(Field.MATCH, m)
              .emit();
        }
        Long staged = a.get(ScheduleCheck.AmountRule.STAGED);
        ScheduleCheck.EstimateInputs ei = lastScheduleCheck.estimates().get(e.id());
        if (ei != null && (staged == null || Math.abs(staged) != Math.abs(e.cents()))) {
          var ev =
              log.event(Code.STAGE_SCHEDULE_ESTIMATE)
                  .with(Field.ID, e.id())
                  .with(Field.EST_LATEST, ei.latestEst())
                  .with(Field.EST_HEAD, ei.headEst())
                  .with(Field.COUNT, ei.payments())
                  .with(Field.ROWS, ei.rows())
                  .with(Field.CHILDREN, ei.templateChildren())
                  .with(Field.XFER, ei.templateXfer())
                  .with(Field.LATEST_ABOVE_NEXT, ei.latestAboveNext());
          if (ei.latestTemplateZero() != null) {
            ev = ev.with(Field.TEMPLATE_ZERO, ei.latestTemplateZero());
          }
          if (ei.headTemplateZero() != null) {
            ev = ev.with(Field.HEAD_TEMPLATE_ZERO, ei.headTemplateZero());
          }
          ev.emit();
          mismatched.put(e, ei);
        }
      }
    }
    for (ScheduleCheck.DateRule rule : ScheduleCheck.DateRule.values()) {
      log.event(Code.STAGE_SCHEDULE_DATE_RULE)
          .with(Field.DATE_RULE, rule)
          .with(Field.EXPLAINED, dateHits.getOrDefault(rule, 0))
          .with(Field.COMPARED, expected.size())
          .emit();
    }
    if (!mismatched.isEmpty()) {
      amountColumnSearch(rawFile, mismatched);
    }
    for (ScheduleCheck.AmountRule rule : ScheduleCheck.AmountRule.values()) {
      log.event(Code.STAGE_SCHEDULE_AMOUNT_RULE)
          .with(Field.AMOUNT_RULE, rule)
          .with(Field.EXPLAINED, amountHits.getOrDefault(rule, 0))
          .with(Field.COMPARED, withAmount)
          .emit();
    }
  }

  /**
   * For listed schedules whose staged amount differs from Money's: every raw table with an
   * hacct-like column, rows of the template's own or partner account, columns whose value equals
   * Money's amount. Logs names only.
   */
  private void amountColumnSearch(
      Path rawFile, Map<ScheduleCheck.Expected, ScheduleCheck.EstimateInputs> mismatched)
      throws SQLException {
    try (RawReader raw = RawReader.open(rawFile, files, log)) {
      Connection c = raw.connection();
      List<String> tables = new ArrayList<>();
      try (var st = c.createStatement();
          var rs =
              st.executeQuery(
                  "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")) {
        while (rs.next()) {
          String n = rs.getString(1);
          if (!n.startsWith("_") && !n.startsWith("TRN") && !n.startsWith("sqlite_")) {
            tables.add(n);
          }
        }
      }
      for (String table : tables) {
        List<String> keys = new ArrayList<>();
        try (var st = c.createStatement();
            var rs =
                st.executeQuery("PRAGMA table_info(\"" + table.replace("\"", "\"\"") + "\")")) {
          while (rs.next()) {
            if (rs.getString(2).toLowerCase(java.util.Locale.ROOT).contains("hacct")) {
              keys.add(rs.getString(2));
            }
          }
        }
        for (String key : keys) {
          for (var m : mismatched.entrySet()) {
            long cents = m.getKey().cents();
            Long[] accts = {m.getValue().ownAccount(), m.getValue().partnerAccount()};
            for (int side = 0; side < 2; side++) {
              if (accts[side] == null) {
                continue;
              }
              String sql =
                  "SELECT * FROM \""
                      + table.replace("\"", "\"\"")
                      + "\" WHERE \""
                      + key.replace("\"", "\"\"")
                      + "\" = ?";
              try (var ps = c.prepareStatement(sql)) {
                ps.setLong(1, accts[side]);
                try (var rs = ps.executeQuery()) {
                  var md = rs.getMetaData();
                  Set<String> hits = new java.util.TreeSet<>();
                  while (rs.next()) {
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                      if (ScheduleCheck.amountMatches(rs.getObject(i), cents)) {
                        hits.add(i + "\u0000" + md.getColumnName(i));
                      }
                    }
                  }
                  for (String h : hits) {
                    int no = Integer.parseInt(h.substring(0, h.indexOf('\u0000')));
                    String col = h.substring(h.indexOf('\u0000') + 1);
                    log.event(Code.STAGE_SCHEDULE_AMOUNT_COLUMN)
                        .with(Field.ID, m.getKey().id())
                        .with(Field.TABLE, Ident.of(table, 0))
                        .with(Field.KEY_COLUMN, Ident.of(key, 0))
                        .with(Field.COLUMN, Ident.of(col, no))
                        .with(Field.SIDE, ScheduleCheck.Side.values()[side])
                        .emit();
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  /** Bill payments: staged, non-void transactions whose TRN.hbillHead names a bill. */
  private static List<ScheduleCheck.Payment> payments(
      Transactions.Result tx, Map<Long, Long> billOfTxn) {
    List<ScheduleCheck.Payment> out = new ArrayList<>();
    for (Transactions.Txn x : tx.txns()) {
      Long head = billOfTxn.get(x.id());
      if (head != null && !x.isVoid()) {
        out.add(new ScheduleCheck.Payment(x.id(), head, x.postedOn(), x.amountCents()));
      }
    }
    return out;
  }

  private static Set<Long> closedIds(Accounts.Result a) {
    Set<Long> ids = new HashSet<>();
    a.accounts()
        .forEach(
            x -> {
              if (x.closedOn() != null) {
                ids.add(x.id());
              }
            });
    return ids;
  }

  private static Map<Long, Long> openings(Transformed t) {
    Map<Long, Long> m = new HashMap<>();
    t.accounts().accounts().forEach(a -> m.put(a.id(), a.openingCents()));
    return m;
  }

  private static Double dbl(ResultSet rs, int col) throws SQLException {
    double d = rs.getDouble(col);
    return rs.wasNull() ? null : d;
  }

  private static String date(java.time.LocalDate d) {
    return d == null ? null : d.toString();
  }

  private static void setReal(PreparedStatement ps, int i, Double v) throws SQLException {
    if (v == null) {
      ps.setNull(i, Types.REAL);
    } else {
      ps.setDouble(i, v);
    }
  }

  private static void writeBudgets(Connection conn, Budgets.Result b) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO budget (id, mode, is_live, frequency,"
                + " interval_count, starts_on, ends_on, src_flags, src_steps, src_frq, src_frq_inst)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      for (Budgets.Budget x : b.budgets()) {
        ps.setLong(1, x.id());
        ps.setString(2, x.mode());
        ps.setInt(3, x.live() ? 1 : 0);
        setText(ps, 4, x.frequency());
        setLong(ps, 5, x.intervalCount() == null ? null : x.intervalCount().longValue());
        setText(ps, 6, date(x.startsOn()));
        setText(ps, 7, date(x.endsOn()));
        setLong(ps, 8, x.srcFlags());
        setLong(ps, 9, x.srcSteps());
        setLong(ps, 10, x.srcFrq());
        setReal(ps, 11, x.srcFrqInst());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO budget_group (id, budget_id, kind, name,"
                + " src_type) VALUES (?, ?, ?, ?, ?)")) {
      for (Budgets.Group x : b.groups()) {
        ps.setLong(1, x.id());
        ps.setLong(2, x.budgetId());
        ps.setString(3, x.kind());
        ps.setString(4, x.name());
        setLong(ps, 5, x.srcType());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO budget_item (id, budget_id, group_id,"
                + " category_id, name, amount_cents, is_custom, monthly_cents, frequency, interval_count, starts_on,"
                + " alert_cents, linked_item_id, src_type, src_flags, src_frq, src_frq_inst)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
      for (Budgets.Item x : b.items()) {
        ps.setLong(1, x.id());
        ps.setLong(2, x.budgetId());
        setLong(ps, 3, x.groupId());
        setLong(ps, 4, x.categoryId());
        setText(ps, 5, x.name());
        setLong(ps, 6, x.amountCents());
        ps.setInt(7, x.custom() ? 1 : 0);
        setLong(ps, 8, x.monthlyCents());
        setText(ps, 9, x.frequency());
        setLong(ps, 10, x.intervalCount() == null ? null : x.intervalCount().longValue());
        setText(ps, 11, date(x.startsOn()));
        setLong(ps, 12, x.alertCents());
        setLong(ps, 13, x.linkedItemId());
        setLong(ps, 14, x.srcType());
        setLong(ps, 15, x.srcFlags());
        setLong(ps, 16, x.srcFrq());
        setReal(ps, 17, x.srcFrqInst());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO budget_item_month (item_id, month," + " amount_cents) VALUES (?, ?, ?)")) {
      for (Budgets.Month x : b.months()) {
        ps.setLong(1, x.itemId());
        ps.setInt(2, x.month());
        ps.setLong(3, x.amountCents());
        ps.addBatch();
      }
      ps.executeBatch();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO savings_goal (id, budget_id, name, target_on,"
                + " amount_cents) VALUES (?, ?, ?, ?, ?)")) {
      for (Budgets.Goal x : b.goals()) {
        ps.setLong(1, x.id());
        setLong(ps, 2, x.budgetId());
        setText(ps, 3, x.name());
        setText(ps, 4, date(x.targetOn()));
        setLong(ps, 5, x.amountCents());
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static void setLong(PreparedStatement ps, int i, Long v) throws SQLException {
    if (v == null) {
      ps.setNull(i, Types.INTEGER);
    } else {
      ps.setLong(i, v);
    }
  }

  private static void setText(PreparedStatement ps, int i, String v) throws SQLException {
    if (v == null) {
      ps.setNull(i, Types.VARCHAR);
    } else {
      ps.setString(i, v);
    }
  }

  static List<String> schemas() throws IOException {
    List<String> out = new ArrayList<>();
    for (String res : SCHEMA_RESOURCES) {
      try (InputStream in = Stager.class.getResourceAsStream(res)) {
        if (in == null) {
          throw new IOException("schema resource missing");
        }
        out.add(new String(in.readAllBytes(), StandardCharsets.UTF_8));
      }
    }
    return out;
  }
}
