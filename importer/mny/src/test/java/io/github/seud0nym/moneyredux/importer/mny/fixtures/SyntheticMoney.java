package io.github.seud0nym.moneyredux.importer.mny.fixtures;

import com.healthmarketscience.jackcess.ColumnBuilder;
import com.healthmarketscience.jackcess.DataType;
import com.healthmarketscience.jackcess.Database;
import com.healthmarketscience.jackcess.DatabaseBuilder;
import com.healthmarketscience.jackcess.DateTimeType;
import com.healthmarketscience.jackcess.Row;
import com.healthmarketscience.jackcess.Table;
import com.healthmarketscience.jackcess.TableBuilder;
import io.github.seud0nym.moneyredux.importer.mny.raw.VerbatimUtf16;
import io.github.seud0nym.moneyredux.importer.mny.stage.AccountNumbers;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Builds a small Money-shaped Access file from synthetic data. Every text, number, date, GUID and
 * blob holds a canary, so any leak into a log is detectable.
 *
 * <p>Jackcess cannot write Money's encrypted MSISAM format, so this is a plain Jet 4 (Access 2003)
 * file. MSISAM is Jet 4 based and reads through the same code once decrypted.
 */
public final class SyntheticMoney {

  public static final String PAYEE = "CANARY_PAYEE_7f3a";
  public static final String MEMO = "CANARY_MEMO_91bc";
  public static final String ACCOUNT = "CANARY_ACCOUNT_a21f";
  public static final String REF = "CANARY_REF_33d0";
  public static final String PASSWORD = "CANARY_PASSWORD_c0de";
  public static final String DIR = "CANARY_DIR_Smith_Jones_4b1e";
  public static final String FILE = "CANARY_FILE_Smith_Jones_5e2d.mny";
  public static final BigDecimal AMOUNT = new BigDecimal("98765.43");
  public static final BigDecimal NUMERIC = new BigDecimal("98765.4321");
  public static final double DOUBLE = 98765.4321d;
  public static final float FLOAT = 98765.5f;
  public static final int FLAGS = 98765001;
  public static final LocalDateTime DATE = LocalDateTime.of(1987, 6, 5, 13, 14, 15);
  public static final String GUID = "{CAFE0000-7F3A-91BC-A21F-33D0C0DE5E2D}";
  public static final byte[] BLOB = "CANARY_BLOB_e7e7".getBytes(StandardCharsets.US_ASCII);

  /** Fragments that must never appear in any output. */
  public static final List<String> CANARIES =
      List.of(
          "CANARY",
          "Smith",
          "Jones",
          "98765",
          "1987",
          "1950",
          "CAFE0000",
          "7f3a",
          "91bc",
          "a21f",
          "33d0",
          "c0de",
          "e7e7",
          "d00d",
          "beef",
          "f00d",
          "Twilite",
          "c1a5",
          "b0b0",
          "b1b1",
          "9a9a",
          "8b8b",
          "5ec7",
          "f1a7",
          "86420",
          "7310",
          "MoneyRedux");

  public static final int BULK_TRN_ROWS = 2_345;
  public static final int SPECIAL_TRN_ROWS = 25;
  public static final int TRN_ROWS = BULK_TRN_ROWS + SPECIAL_TRN_ROWS;
  public static final int TRN_COLUMNS = 20;
  public static final int SPLIT_LINK_ROWS = 6;
  public static final int XFER_ROWS = 7;
  public static final int ACCT_ROWS = 9;

  /** The number of account 1, whose last four letters and digits are "7310". */
  public static final String ACCOUNT_NUMBER = "062-555 86427310";

  public static final int CAT_ROWS = 14;
  public static final String CLASS_ONE = "CANARY_CLASS_c1a5";
  public static final String CLASS_VALUE_A = "CANARY_CLASSVAL_A_b0b0";
  public static final String CLASS_VALUE_B = "CANARY_CLASSVAL_B_b1b1";
  public static final String PROGRAM = "CANARY_PROGRAM_9a9a";
  public static final String MEMBERSHIP_NO = "CANARY_MEMBERNO_8b8b";
  public static final String SECURITY = "CANARY_SECURITY_5ec7";
  public static final String INSTITUTION = "CANARY_FI_f1a7";
  public static final int PAY_ROWS = 6;
  public static final String CAT_INCOME = "CANARY_CAT_INCOME_d00d";
  public static final String CAT_EXPENSE = "CANARY_CAT_EXPENSE_beef";
  public static final String CAT_FOOD = "CANARY_CAT_FOOD_f00d";
  public static final LocalDateTime LATE_OPEN = LocalDateTime.of(1990, 1, 1, 0, 0);
  public static final LocalDateTime SENTINEL_DATE = LocalDateTime.of(1899, 12, 30, 0, 0);

  /**
   * An excluded transaction with a date earlier than all others, which must be ignored for open
   * dates.
   */
  public static final LocalDateTime EXCLUDED_EARLY = LocalDateTime.of(1950, 1, 1, 0, 0);

  /**
   * TRN.hacct of row i: null every 10th, account 4 every 7th, else accounts 1 and 2 alternating.
   */
  public static Integer trnAccount(int i) {
    if (i % 10 == 0) {
      return null;
    }
    return i % 7 == 0 ? 4 : 1 + i % 2;
  }

  public static LocalDateTime trnDate(int i) {
    return i == 1 ? EXCLUDED_EARLY : DATE.plusDays(i);
  }

  /**
   * Row 1 carries the canary flags (which include excluded bits); rows 25, 75, 125, ... are voided.
   */
  public static int trnFlags(int i) {
    return i == 1 ? FLAGS : (i % 50 == 25 ? 0x100 : 0);
  }

  /**
   * TRN.lHcls1 of bulk row i: value 12 every 9th row, 13 every 11th, a dangling 777 on row 7, else
   * none.
   */
  public static int trnClass1(int i) {
    return i == 7 ? 777 : i % 9 == 0 ? 12 : i % 11 == 0 ? 13 : -1;
  }

  /** Bulk row amount: the canary amount, negative every third row. */
  public static BigDecimal trnAmount(int i) {
    return i % 3 == 0 ? AMOUNT.negate() : AMOUNT;
  }

  public static final String SPACED_TABLE = "Advisor Custom Pool";
  public static final String ODD_TABLE = "Odd$Name";

  private SyntheticMoney() {}

  /**
   * An account number as Money scrambles it: each unit XORed with the file's key. The key has
   * halves of surrogate pairs in it, as a real one can.
   */
  public static String scrambled(String number) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < number.length(); i++) {
      char key =
          switch (i) {
            case 2 -> 0xD835;
            case 5 -> 0xDC12;
            default -> (char) (0xB18E + i * 0x0357);
          };
      out.append((char) (number.charAt(i) ^ key));
    }
    return out.toString();
  }

  /** Creates {@code <root>/CANARY_DIR.../CANARY_FILE...mny} and returns its path. */
  public static Path create(Path root) throws Exception {
    Path dir = Files.createDirectories(root.resolve(DIR));
    Path file = dir.resolve(FILE);
    create(file, List.of());
    return file;
  }

  /** Creates the fixture at {@code file}, plus empty tables with the given extra names. */
  public static void create(Path file, List<String> extraTables) throws Exception {
    try (Database db = DatabaseBuilder.create(Database.FileFormat.V2003, file.toFile())) {
      db.setDateTimeType(DateTimeType.LOCAL_DATE_TIME);

      Table acct =
          new TableBuilder("ACCT")
              .addColumn(new ColumnBuilder("hacct", DataType.LONG))
              .addColumn(new ColumnBuilder("szFull", DataType.TEXT))
              .addColumn(new ColumnBuilder("amtOpen", DataType.MONEY))
              .addColumn(new ColumnBuilder("dtOpen", DataType.SHORT_DATE_TIME))
              .addColumn(new ColumnBuilder("fClosed", DataType.BOOLEAN))
              .addColumn(new ColumnBuilder("at", DataType.LONG))
              .addColumn(new ColumnBuilder("bKind", DataType.BYTE))
              .addColumn(new ColumnBuilder("hacctRel", DataType.LONG))
              .addColumn(new ColumnBuilder("hfi", DataType.LONG))
              .addColumn(new ColumnBuilder("fFavorite", DataType.BOOLEAN))
              .addColumn(new ColumnBuilder("amtLimit", DataType.MONEY))
              .addColumn(new ColumnBuilder("mComment", DataType.MEMO))
              .addColumn(new ColumnBuilder("cpm", DataType.LONG))
              .addColumn(new ColumnBuilder("dtOpenRec", DataType.SHORT_DATE_TIME))
              .addColumn(new ColumnBuilder("dtEndRec", DataType.SHORT_DATE_TIME))
              .addColumn(new ColumnBuilder("mNum", DataType.MEMO))
              .toTable(db);
      // hacct, name, opening, opened, closed, type, byte, related, institution, favourite, limit,
      // comment, and for the card its payment code and last statement (null where left out)
      acct.addRow(
          1,
          ACCOUNT,
          AMOUNT,
          DATE,
          false,
          0,
          (byte) 200,
          null,
          1,
          true,
          null,
          MEMO + "_ACCT"); // bank, institution 1, favourite, with a comment
      acct.addRow(
          2,
          ACCOUNT.toLowerCase(),
          AMOUNT.negate(),
          null,
          false,
          1,
          (byte) 7,
          -1,
          -1,
          false,
          new BigDecimal("-86420.0000"), // canary limit "86420"
          null,
          1,
          LocalDateTime.of(2026, 2, 16, 0, 0),
          LocalDateTime.of(2026, 3, 15, 0, 0)); // dup name, no date, card limit stored negative
      acct.addRow(
          3, null, null, null, false, 5, null, 4, null, false, null, null); // no name, no txns
      acct.addRow(
          4,
          " " + ACCOUNT + "_CASH ",
          AMOUNT,
          LATE_OPEN,
          true,
          2,
          (byte) 1,
          3,
          99,
          false,
          new BigDecimal("250.0000"),
          null); // late open, closed, dangling institution, limit on a cash account
      acct.addRow(
          5, "_Twilite", null, null, false, 0, null, null, null, false, null, null); // special row
      acct.addRow(
          6,
          ACCOUNT + "_LOAN",
          null,
          DATE,
          false,
          6,
          null,
          99,
          -1,
          false,
          null,
          null); // dangling related
      acct.addRow(
          7,
          ACCOUNT + "_ASSET",
          AMOUNT,
          SENTINEL_DATE,
          false,
          3,
          null,
          null,
          null,
          false,
          null,
          null); // sentinel date
      acct.addRow(
          8,
          ACCOUNT + "_LIAB",
          AMOUNT,
          DATE,
          false,
          4,
          null,
          8,
          -1,
          false,
          null,
          null); // related to self
      // The marker account, and a number scrambled with the same key.
      Charset charset = db.getCharset();
      db.setCharset(VerbatimUtf16.CHARSET);
      Object[] marker = new Object[acct.getColumnCount()];
      marker[0] = 9;
      marker[1] = AccountNumbers.MARKER_NAME;
      marker[4] = false;
      marker[5] = 0;
      marker[9] = false;
      marker[15] = scrambled(AccountNumbers.MARKER_NUMBER);
      acct.addRow(marker);
      for (Row r : acct) {
        if (r.getInt("hacct") == 1) {
          r.put("mNum", scrambled(ACCOUNT_NUMBER));
          acct.updateRow(r);
        }
      }
      db.setCharset(charset);

      Table fi =
          new TableBuilder("FI")
              .addColumn(new ColumnBuilder("hfi", DataType.LONG))
              .addColumn(new ColumnBuilder("szFull", DataType.TEXT))
              .addColumn(new ColumnBuilder("fHidden", DataType.BOOLEAN))
              .addColumn(new ColumnBuilder("mComment", DataType.MEMO))
              .toTable(db);
      // hfi, name, hidden, comment
      fi.addRow(1, INSTITUTION, false, null);
      fi.addRow(2, INSTITUTION.toLowerCase(), false, null); // duplicate name
      fi.addRow(3, null, true, MEMO + "_FI"); // no name, hidden, with a comment

      Table trn =
          new TableBuilder("TRN")
              .addColumn(new ColumnBuilder("htrn", DataType.LONG))
              .addColumn(new ColumnBuilder("hacct", DataType.LONG))
              .addColumn(new ColumnBuilder("amt", DataType.MONEY))
              .addColumn(new ColumnBuilder("dt", DataType.SHORT_DATE_TIME))
              .addColumn(new ColumnBuilder("szId", DataType.TEXT))
              .addColumn(new ColumnBuilder("mMemo", DataType.MEMO))
              .addColumn(new ColumnBuilder("grftt", DataType.LONG))
              .addColumn(new ColumnBuilder("sguid", DataType.GUID))
              .addColumn(new ColumnBuilder("dRate", DataType.DOUBLE))
              .addColumn(new ColumnBuilder("fRate", DataType.FLOAT))
              .addColumn(new ColumnBuilder("nQty", DataType.NUMERIC).setPrecision(18).setScale(4))
              .addColumn(new ColumnBuilder("rgbBin", DataType.BINARY))
              .addColumn(new ColumnBuilder("oleBlob", DataType.OLE))
              .addColumn(new ColumnBuilder("lHpay", DataType.LONG))
              .addColumn(new ColumnBuilder("cs", DataType.LONG))
              .addColumn(new ColumnBuilder("hcat", DataType.LONG))
              .addColumn(new ColumnBuilder("lHcls1", DataType.LONG))
              .addColumn(new ColumnBuilder("lHcls2", DataType.LONG))
              .addColumn(new ColumnBuilder("act", DataType.LONG))
              .addColumn(new ColumnBuilder("hsec", DataType.LONG))
              .toTable(db);
      for (int i = 1; i <= BULK_TRN_ROWS; i++) {
        boolean sparse = i % 10 == 0;
        trn.addRow(
            i,
            trnAccount(i),
            trnAmount(i),
            trnDate(i),
            REF + i,
            MEMO + "_" + i,
            trnFlags(i),
            sparse ? null : GUID,
            DOUBLE,
            FLOAT,
            NUMERIC,
            sparse ? null : BLOB,
            sparse ? null : BLOB,
            i % 4 == 0 ? -1 : (i % 5 == 0 ? 999 : 1),
            i == 4 ? 7 : i % 3,
            i % 6 == 0 ? -1 : (i == 8 ? 999 : 5),
            trnClass1(i),
            i == 13 ? 14 : -1,
            -1,
            null);
      }
      LocalDateTime d = DATE.plusDays(100);
      // htrn, hacct, cents, hcat, grftt, date
      Object[][] special = {
        {3001, 1, -10000, -1, 0, d}, // split parent
        {3002, 1, -6000, 3, 0, d}, // child 0
        {3003, 1, -4000, 5, 0, d}, // child 1
        {3004, 2, -3000, -1, 0, d}, // split parent with duplicate iSplit
        {3005, 2, -1000, 3, 0, d},
        {3006, 2, -2000, 3, 0, d},
        {3007, 1, -500, 3, 0, d}, // child of 3008, which has no account: orphan
        {3008, null, -500, -1, 0, d},
        {3010, 1, -25000, -1, 0, d}, // transfer pair 3010 <-> 3011
        {3011, 2, 25000, -1, 0, d},
        {3013, 4, 6000, -1, 0, d}, // transfer to split child 3002
        {3014, 1, 500, -1, 0, d}, // transfer to a missing row
        {3015, 5, 100, -1, 0, d}, // account is the skipped _Twilite row
        {3016, 1, 100, -1, 0, SENTINEL_DATE},
        {3017, 77, 100, -1, 0, d}, // unknown account
        {3018, 2, 100, -1, 1 << 14, d}, // excluded
        {3019, 1, 100, -1, 0, d}, // 3019 linked to both 3020 and 3021: conflict
        {3020, 2, 100, -1, 0, d},
        {3021, 2, 100, -1, 0, d},
      };
      for (Object[] r : special) {
        trn.addRow(
            r[0],
            r[1],
            BigDecimal.valueOf(((Integer) r[2]).longValue(), 2),
            r[5],
            null,
            MEMO + "_S" + r[0],
            r[4],
            null,
            null,
            null,
            null,
            null,
            null,
            -1,
            1,
            r[3],
            r[0].equals(3003) ? 12 : -1,
            -1,
            -1,
            null);
      }
      // Investment rows (grftt bit 4) in account 6: htrn, cents, extra flags, act, class 1
      Object[][] invest = {
        {3030, -50000, 0, 1, -1}, // buy, paid by cash-side row 3031 in account 1
        {3032, 1200, 0, 3, 13}, // dividend, not linked; carries a classification
        {3033, 100, 0x100, 1, -1}, // voided investment row
        {3035, -700, 0, 13, -1}, // 3035 <-> 3036: two investment rows linked (remove 3, add 1)
        {3036, 700, 0, 9, -1},
      };
      for (Object[] r : invest) {
        trn.addRow(
            r[0],
            6,
            BigDecimal.valueOf(((Integer) r[1]).longValue(), 2),
            d,
            null,
            MEMO + "_I" + r[0],
            0x10 | (Integer) r[2],
            null,
            null,
            null,
            null,
            null,
            null,
            -1,
            1,
            -1,
            r[4],
            -1,
            r[3],
            7);
      }
      trn.addRow(
          3031,
          1,
          BigDecimal.valueOf(-50000, 2),
          d,
          null,
          MEMO + "_S3031",
          0,
          null,
          null,
          null,
          null,
          null,
          null,
          -1,
          1,
          -1,
          -1,
          -1,
          -1,
          null);

      Table sec =
          new TableBuilder("SEC")
              .addColumn(new ColumnBuilder("hsec", DataType.LONG))
              .addColumn(new ColumnBuilder("szFull", DataType.TEXT))
              .addColumn(new ColumnBuilder("szSymbol", DataType.TEXT))
              .addColumn(new ColumnBuilder("sct", DataType.LONG))
              .addColumn(new ColumnBuilder("fHidden", DataType.BOOLEAN))
              .toTable(db);
      sec.addRow(7, SECURITY, "CNRY", 1, false);
      sec.addRow(8, SECURITY + "_EIGHT", null, 2, true);
      sec.addRow(9, SECURITY + "_NINE", null, 1, false);

      Table sp =
          new TableBuilder("SP")
              .addColumn(new ColumnBuilder("hsp", DataType.LONG))
              .addColumn(new ColumnBuilder("dt", DataType.SHORT_DATE_TIME))
              .addColumn(new ColumnBuilder("hsec", DataType.LONG))
              .addColumn(new ColumnBuilder("dPrice", DataType.DOUBLE))
              .toTable(db);
      sp.addRow(1, DATE.plusDays(50), 7, 2.5);
      sp.addRow(2, DATE.plusDays(200), 7, 3.25);
      sp.addRow(3, DATE.plusDays(200), 7, 3.5); // same day: latest entered wins
      sp.addRow(4, DATE.plusDays(200), 99, 1.0); // no such security
      sp.addRow(5, SENTINEL_DATE, 8, 1.0); // unusable date

      Table inv =
          new TableBuilder("TRN_INV")
              .addColumn(new ColumnBuilder("htrn", DataType.LONG))
              .addColumn(new ColumnBuilder("dPrice", DataType.DOUBLE))
              .addColumn(new ColumnBuilder("qty", DataType.DOUBLE))
              .addColumn(new ColumnBuilder("amtCmn", DataType.MONEY))
              .addColumn(new ColumnBuilder("lott", DataType.LONG))
              .addColumn(new ColumnBuilder("amtInt", DataType.MONEY))
              .toTable(db);
      inv.addRow(3030, 2.0, 10.0, new BigDecimal("9.95"), -1, null); // buy 10
      inv.addRow(3033, 1.0, 1.0, null, -1, null); // voided buy
      inv.addRow(3035, 3.0, 3.0, null, -1, null); // remove 3
      inv.addRow(3036, 0.0, 1.0, null, -1, null); // add 1
      inv.addRow(9999, 1.0, 1.0, null, -1, null); // not an investment transaction

      Table lot =
          new TableBuilder("LOT")
              .addColumn(new ColumnBuilder("hlot", DataType.LONG))
              .addColumn(new ColumnBuilder("htrnBuy", DataType.LONG))
              .addColumn(new ColumnBuilder("qty", DataType.DOUBLE))
              .addColumn(new ColumnBuilder("hacct", DataType.LONG))
              .addColumn(new ColumnBuilder("hsec", DataType.LONG))
              .addColumn(new ColumnBuilder("hlotOpen", DataType.LONG))
              .addColumn(new ColumnBuilder("lott", DataType.LONG))
              .addColumn(new ColumnBuilder("htrnOpen", DataType.LONG))
              .addColumn(new ColumnBuilder("htrnClose", DataType.LONG))
              .addColumn(new ColumnBuilder("dtOpen", DataType.SHORT_DATE_TIME))
              .addColumn(new ColumnBuilder("dtClose", DataType.SHORT_DATE_TIME))
              .toTable(db);
      lot.addRow(1, 3030, 8.0, 6, 7, null, 1, 3030, null, d, SENTINEL_DATE); // open
      lot.addRow(2, 3030, 2.0, 6, 7, 1, 1, 3030, 3035, d, d); // closed by the removal
      lot.addRow(3, 3030, 1.0, 77, 7, null, 1, 3030, null, d, SENTINEL_DATE); // unknown account

      Table bill =
          new TableBuilder("BILL")
              .addColumn(new ColumnBuilder("hbill", DataType.LONG))
              .addColumn(new ColumnBuilder("st", DataType.LONG))
              .addColumn(new ColumnBuilder("frq", DataType.LONG))
              .addColumn(new ColumnBuilder("cFrqInst", DataType.DOUBLE))
              .addColumn(new ColumnBuilder("dt", DataType.SHORT_DATE_TIME))
              .addColumn(new ColumnBuilder("iinstNextUnpaid", DataType.LONG))
              .addColumn(new ColumnBuilder("dtMax", DataType.SHORT_DATE_TIME))
              .addColumn(new ColumnBuilder("cInstMax", DataType.LONG))
              .addColumn(new ColumnBuilder("itrnLink", DataType.LONG))
              .addColumn(new ColumnBuilder("hbillHead", DataType.LONG))
              .addColumn(new ColumnBuilder("iinst", DataType.LONG))
              .addColumn(new ColumnBuilder("lHtrn", DataType.LONG))
              .addColumn(new ColumnBuilder("cEstInst", DataType.LONG))
              .addColumn(new ColumnBuilder("cDaysAutoEnter", DataType.LONG))
              .toTable(db);
      // hbill, st, frq, cFrqInst, dt, next unpaid, dtMax, cInstMax, itrnLink, head, iinst,
      // template, est, auto
      bill.addRow(1, 1, 3, 1.0, DATE.plusDays(400), 2, SENTINEL_DATE, -1, -1, 1, 0, 3018, -1, -1);
      bill.addRow(2, 1, 3, 1.0, DATE.plusDays(430), 2, SENTINEL_DATE, -1, -1, 1, 1, 3001, -1, 3);
      bill.addRow(
          3, 2, 2, 0.5, DATE.plusDays(10), 0, DATE.plusDays(100), 12, -1, 3, 0, 77777, -1, -1);
      LocalDateTime far = LocalDateTime.of(2099, 1, 15, 0, 0);
      bill.addRow(
          4, 3, 5, 1.0, far, 0, SENTINEL_DATE, -1, -1, 4, 0, 3018, -1, -1); // yearly, status 3
      bill.addRow(
          5,
          1,
          3,
          1.0,
          LocalDateTime.of(2099, 2, 28, 0, 0),
          0,
          SENTINEL_DATE,
          -1,
          -1,
          5,
          0,
          3010,
          -1,
          0); // monthly transfer
      bill.addRow(
          6,
          1,
          5,
          1.0,
          LocalDateTime.of(2099, 3, 10, 0, 0),
          1,
          SENTINEL_DATE,
          -1,
          -1,
          6,
          0,
          3001,
          -1,
          -1); // split template
      bill.addRow(7, 1, 3, 1.0, far, 2, SENTINEL_DATE, 2, -1, 7, 0, 3018, -1, -1); // reached max

      Table split =
          new TableBuilder("TRN_SPLIT")
              .addColumn(new ColumnBuilder("htrn", DataType.LONG))
              .addColumn(new ColumnBuilder("htrnParent", DataType.LONG))
              .addColumn(new ColumnBuilder("iSplit", DataType.LONG))
              .toTable(db);
      split.addRow(3002, 3001, 0);
      split.addRow(3003, 3001, 1);
      split.addRow(3005, 3004, 1);
      split.addRow(3006, 3004, 1);
      split.addRow(3007, 3008, 0);
      split.addRow(88888, 3001, 5); // child not in TRN

      Table xfer =
          new TableBuilder("TRN_XFER")
              .addColumn(new ColumnBuilder("htrnFrom", DataType.LONG))
              .addColumn(new ColumnBuilder("htrnLink", DataType.LONG))
              .toTable(db);
      xfer.addRow(3010, 3011);
      xfer.addRow(3013, 3002);
      xfer.addRow(3014, 99999);
      xfer.addRow(3019, 3020);
      xfer.addRow(3019, 3021);
      xfer.addRow(3031, 3030);
      xfer.addRow(3035, 3036);

      Table cat =
          new TableBuilder("CAT")
              .addColumn(new ColumnBuilder("hcat", DataType.LONG))
              .addColumn(new ColumnBuilder("hcatParent", DataType.LONG))
              .addColumn(new ColumnBuilder("nLevel", DataType.LONG))
              .addColumn(new ColumnBuilder("szFull", DataType.TEXT))
              .addColumn(new ColumnBuilder("fHidden", DataType.BOOLEAN))
              .addColumn(new ColumnBuilder("lType", DataType.LONG))
              .addColumn(new ColumnBuilder("hct", DataType.LONG))
              .addColumn(new ColumnBuilder("fTax", DataType.BOOLEAN))
              .toTable(db);
      // hcat, parent, level, name, hidden, type, classification, tax-related
      cat.addRow(1, null, 0, CAT_INCOME, false, 2, null, false); // income root
      cat.addRow(2, -1, 0, CAT_EXPENSE, false, 0, null, false); // expense root
      cat.addRow(3, 2, 1, CAT_EXPENSE + " : " + CAT_FOOD, false, 1, null, true); // full-path name
      cat.addRow(4, 3, 2, CAT_FOOD + "_SUB", true, null, null, true); // hidden, type from parent
      cat.addRow(5, 1, 1, CAT_INCOME + "_SALARY", false, 3, null, true);
      cat.addRow(
          6, 2, 1, CAT_FOOD.toLowerCase(), false, 0, null, false); // sibling name clash with 3
      cat.addRow(7, 999, 1, CAT_EXPENSE + "_ORPHAN", false, 0, null, false); // dangling parent
      cat.addRow(8, 1, 1, CAT_INCOME + "_ODD", false, 0, null, false); // differs from parent
      cat.addRow(9, 10, 1, CAT_EXPENSE + "_LOOP_A", false, 0, null, false); // cycle 9 <-> 10
      cat.addRow(10, 9, 1, CAT_EXPENSE + "_LOOP_B", false, 0, null, false);
      cat.addRow(11, 2, 1, "  ", false, 0, null, false); // blank name
      cat.addRow(12, null, 0, CLASS_VALUE_A, false, -1, 1, false); // classification values of CT 1
      cat.addRow(13, null, 0, CLASS_VALUE_B, false, -1, 1, false);
      cat.addRow(
          14, null, 0, CLASS_VALUE_A + "_NOCT", false, -1, null, false); // classification unknown

      Table ct =
          new TableBuilder("CT")
              .addColumn(new ColumnBuilder("hct", DataType.LONG))
              .addColumn(new ColumnBuilder("szFull", DataType.TEXT))
              .addColumn(new ColumnBuilder("fldTrn", DataType.LONG))
              .addColumn(new ColumnBuilder("ctid", DataType.LONG))
              .toTable(db);
      ct.addRow(1, CLASS_ONE, 46, 1); // ctid is the slot
      ct.addRow(2, CLASS_ONE + "_TWO", -1, 2);

      Table pgm =
          new TableBuilder("PGM")
              .addColumn(new ColumnBuilder("hpgm", DataType.LONG))
              .addColumn(new ColumnBuilder("pgmt", DataType.LONG))
              .addColumn(new ColumnBuilder("szFull", DataType.TEXT))
              .addColumn(new ColumnBuilder("pgc", DataType.LONG))
              .addColumn(new ColumnBuilder("unitt", DataType.LONG))
              .addColumn(new ColumnBuilder("fClosed", DataType.BOOLEAN))
              .addColumn(new ColumnBuilder("dPeriodExpire", DataType.DOUBLE))
              .addColumn(new ColumnBuilder("mNum", DataType.MEMO))
              .addColumn(new ColumnBuilder("mMemo", DataType.MEMO))
              .addColumn(new ColumnBuilder("mURL", DataType.MEMO))
              .toTable(db);
      pgm.addRow(
          1,
          2,
          PROGRAM,
          -1,
          1,
          false,
          12.0,
          MEMBERSHIP_NO,
          MEMO + "_PGM",
          "https://canary.invalid/9a9a");

      Table awd =
          new TableBuilder("AWD")
              .addColumn(new ColumnBuilder("hawd", DataType.LONG))
              .addColumn(new ColumnBuilder("hpgm", DataType.LONG))
              .addColumn(new ColumnBuilder("lHacct", DataType.LONG))
              .addColumn(new ColumnBuilder("awdt", DataType.LONG))
              .addColumn(new ColumnBuilder("dt", DataType.SHORT_DATE_TIME))
              .addColumn(new ColumnBuilder("dUnits", DataType.DOUBLE))
              .addColumn(new ColumnBuilder("mMemo", DataType.MEMO))
              .addColumn(new ColumnBuilder("fExpireEntered", DataType.BOOLEAN))
              .addColumn(new ColumnBuilder("dtExpire", DataType.SHORT_DATE_TIME))
              .toTable(db);
      // hawd, program, account, type, date, units, memo, expire entered, expires
      awd.addRow(1, 1, 1, 0, DATE, 98765.5, MEMO + "_AWD", false, SENTINEL_DATE);
      awd.addRow(2, 1, -1, 1, DATE.plusDays(1), -200.0, null, true, DATE.plusDays(365));
      awd.addRow(3, 9, 1, 0, DATE, 1.0, null, false, SENTINEL_DATE); // no such program
      awd.addRow(
          4,
          1,
          77,
          2,
          DATE,
          0.1234567,
          null,
          false,
          SENTINEL_DATE); // unknown account, rounded units
      awd.addRow(5, 1, 1, 2, SENTINEL_DATE, 1.0, null, false, SENTINEL_DATE); // unusable date

      Table pay =
          new TableBuilder("PAY")
              .addColumn(new ColumnBuilder("hpay", DataType.LONG))
              .addColumn(new ColumnBuilder("szFull", DataType.TEXT))
              .addColumn(new ColumnBuilder("hpayParent", DataType.LONG))
              .addColumn(new ColumnBuilder("fHidden", DataType.BOOLEAN))
              .toTable(db);
      pay.addRow(1, PAYEE, null, false);
      pay.addRow(2, null, null, false);
      pay.addRow(3, " " + PAYEE + "_PADDED ", -1, false);
      pay.addRow(4, PAYEE, null, false); // duplicate names are allowed
      pay.addRow(5, PAYEE + "_ALIAS", 1, true); // a name variation of payee 1
      pay.addRow(6, PAYEE + "_ALIAS_ORPHAN", 999, true); // parent names no payee: dropped

      Table spaced =
          new TableBuilder(SPACED_TABLE)
              .addColumn(new ColumnBuilder("id", DataType.LONG))
              .addColumn(new ColumnBuilder("Pool Name", DataType.TEXT))
              .toTable(db);
      spaced.addRow(1, PAYEE);

      Table odd =
          new TableBuilder(ODD_TABLE)
              .addColumn(new ColumnBuilder("id", DataType.LONG))
              .addColumn(new ColumnBuilder("odd$col", DataType.TEXT))
              .toTable(db);
      odd.addRow(1, MEMO);

      new TableBuilder("EMPTY_TBL").addColumn(new ColumnBuilder("id", DataType.LONG)).toTable(db);

      for (String name : extraTables) {
        new TableBuilder(name).addColumn(new ColumnBuilder("id", DataType.LONG)).toTable(db);
      }
    }
  }

  /** Number of tables {@link #create(Path)} makes. */
  public static final int TABLES = 18;

  /** Table numbers in the archive (tables sorted by name). */
  public static final int ACCT_TABLE_NO = 1;

  public static final int SPACED_TABLE_NO = 3;
  public static final int FI_TABLE_NO = 8;
  public static final int ODD_TABLE_NO = 10;
  public static final int PAY_TABLE_NO = 11;
  public static final int TRN_TABLE_NO = 15;
  public static final int XFER_TABLE_NO = 18;

  /** Total rows across all tables. */
  public static final int PGM_ROWS = 1;

  public static final int FI_ROWS = 3;

  public static final int AWD_ROWS = 5;
  public static final int CT_ROWS = 2;
  public static final int SEC_ROWS = 3;
  public static final int SP_ROWS = 5;
  public static final int TRN_INV_ROWS = 5;
  public static final int LOT_ROWS = 3;
  public static final int BILL_ROWS = 7;
  public static final int TOTAL_ROWS =
      BILL_ROWS
          + ACCT_ROWS
          + AWD_ROWS
          + 1
          + CAT_ROWS
          + CT_ROWS
          + 0
          + FI_ROWS
          + LOT_ROWS
          + 1
          + PAY_ROWS
          + PGM_ROWS
          + SEC_ROWS
          + SP_ROWS
          + TRN_ROWS
          + TRN_INV_ROWS
          + SPLIT_LINK_ROWS
          + XFER_ROWS;
}
