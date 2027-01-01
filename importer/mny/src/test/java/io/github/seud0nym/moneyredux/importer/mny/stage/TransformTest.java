package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TransformTest {

  static final LocalDate RUN = LocalDate.of(2026, 1, 1);

  @Test
  void centsAreExact() {
    assertEquals(12345, MoneyValues.cents("123.4500"));
    assertEquals(-5, MoneyValues.cents("-0.05"));
    assertEquals(0, MoneyValues.cents("0.0000"));
    assertThrows(ArithmeticException.class, () -> MoneyValues.cents("1.005"));
  }

  @Test
  void usableDateRejectsSentinels() {
    assertEquals(LocalDate.of(2001, 2, 3), MoneyValues.usableDate("2001-02-03T10:11:12"));
    assertNull(MoneyValues.usableDate("1899-12-30T00:00:00"));
    assertNull(MoneyValues.usableDate("9999-12-31T00:00:00"));
    assertNull(MoneyValues.usableDate(null));
    assertNull(MoneyValues.usableDate("junk"));
  }

  @Test
  void accountWithNoDatesAnywhereUsesRunDate() {
    var r =
        Accounts.transform(
            List.of(new Accounts.Row(1, "A", 0L, null, "0", false, null, null, false, null, null)),
            Map.of(),
            null,
            RUN,
            Set.of());
    assertEquals(RUN, r.accounts().get(0).openedOn());
    assertEquals(1, r.tally().get(Adjustment.OPEN_DATE_FROM_RUN_DATE));
  }

  @Test
  void closedAccountWithoutTransactionsClosesOnItsOpenDate() {
    var r =
        Accounts.transform(
            List.of(
                new Accounts.Row(
                    1, "A", 0L, "2001-01-01T00:00:00", "0", true, null, null, false, null, null)),
            Map.of(),
            null,
            RUN,
            Set.of());
    assertEquals(LocalDate.of(2001, 1, 1), r.accounts().get(0).closedOn());
  }

  @Test
  void triplicateNamesGetIncreasingSuffixes() {
    var r =
        Accounts.transform(
            List.of(
                new Accounts.Row(3, "a", 0L, null, "0", false, null, null, false, null, null),
                new Accounts.Row(1, "A", 0L, null, "0", false, null, null, false, null, null),
                new Accounts.Row(2, "A ", 0L, null, "0", false, null, null, false, null, null)),
            Map.of(),
            null,
            RUN,
            Set.of());
    assertEquals(
        List.of("A", "A (2)", "a (3)"), r.accounts().stream().map(Accounts.Account::name).toList());
  }

  @Test
  void duplicateAccountIdStops() {
    assertThrows(
        StepFailure.class,
        () ->
            Accounts.transform(
                List.of(
                    new Accounts.Row(1, "A", 0L, null, "0", false, null, null, false, null, null),
                    new Accounts.Row(1, "B", 0L, null, "0", false, null, null, false, null, null)),
                Map.of(),
                null,
                RUN,
                Set.of()));
  }

  @Test
  void unknownAndNullTypesAreCountedNotMapped() {
    var r =
        Accounts.transform(
            List.of(
                new Accounts.Row(1, "A", 9L, null, "0", false, null, null, false, null, null),
                new Accounts.Row(2, "B", null, null, "0", false, null, null, false, null, null)),
            Map.of(),
            null,
            RUN,
            Set.of());
    assertEquals(Map.of(9L, 1, -1L, 1), r.unknownTypes());
  }

  static Categories.Row cat(long id, Long parent, String name, Long type) {
    return new Categories.Row(id, parent, name, type, false);
  }

  @Test
  void threeNodeCycleAndSelfParentAreBroken() {
    var r =
        Categories.transform(
            List.of(
                cat(5, 7L, "C", 0L),
                cat(6, 5L, "B", 0L),
                cat(7, 6L, "A", 0L),
                cat(8, 8L, "Self", 0L)));
    Map<Long, Long> parents = new java.util.HashMap<>();
    r.categories().forEach(c -> parents.put(c.id(), c.parentId()));
    assertNull(parents.get(5L));
    assertEquals(5L, parents.get(6L));
    assertEquals(6L, parents.get(7L));
    assertNull(parents.get(8L));
    assertEquals(2, r.tally().get(Adjustment.PARENT_CYCLE));
    assertEquals(
        List.of(5L, 8L, 6L, 7L),
        r.categories().stream().map(Categories.Category::id).toList(),
        "parents are inserted before children");
  }

  @Test
  void leafIsOnlyStrippedAtASeparator() {
    var r =
        Categories.transform(
            List.of(
                cat(1, null, "Car", 0L),
                cat(2, 1L, "Carpet", 0L),
                cat(3, 1L, "Car:Fuel", 0L),
                cat(4, 1L, "Car : Tolls", 0L),
                cat(5, 1L, "Car:", 0L)));
    assertEquals(
        List.of("Car", "Carpet", "Fuel", "Tolls", "Car:"),
        r.categories().stream().map(Categories.Category::name).toList());
  }

  @Test
  void expenseTypeIsTheCategorysOwnAndNecessaryWhenMoneyStoresNone() {
    var r =
        Categories.transform(
            List.of(
                cat(1, null, "Necessary", 0L),
                cat(2, 1L, "Discretionary", 1L),
                cat(3, 1L, "No type, kind from its parent", -1L),
                cat(4, 1L, "Null type", null),
                cat(5, null, "Income", 2L),
                cat(6, 5L, "Other income", 3L),
                cat(7, 1L, "Unknown type", 7L),
                cat(8, 5L, "Income with no type", -1L),
                cat(9, null, "Heading", -1L),
                cat(10, 9L, "Under the heading", 1L)));
    Map<Long, String> types = new java.util.TreeMap<>();
    r.categories()
        .forEach(c -> types.put(c.id(), c.srcType() + " " + c.kind() + " " + c.expenseType()));
    assertEquals(
        Map.of(
            1L, "0 EXPENSE NECESSARY",
            2L, "1 EXPENSE DISCRETIONARY",
            3L, "-1 EXPENSE NECESSARY",
            4L, "null EXPENSE null",
            5L, "2 INCOME null",
            6L, "3 INCOME null",
            7L, "7 EXPENSE null",
            8L, "-1 INCOME null",
            9L, "-1 EXPENSE null",
            10L, "1 EXPENSE DISCRETIONARY"),
        types);
    assertEquals(1, r.tally().get(Adjustment.EXPENSE_TYPE_DEFAULT_NECESSARY));
  }

  @Test
  void sameNameUnderDifferentParentsIsFine() {
    var r =
        Categories.transform(
            List.of(
                cat(1, null, "A", 0L),
                cat(2, null, "B", 0L),
                cat(3, 1L, "X", 0L),
                cat(4, 2L, "X", 0L)));
    assertEquals(0, r.tally().get(Adjustment.NAME_DUPLICATE_RENAMED));
  }

  @Test
  void rootWithoutTypeTakesTheKindItsChildrenAgreeOn() {
    var r =
        Categories.transform(
            List.of(
                cat(1, null, "In", 7L),
                cat(2, 1L, "Salary", 2L),
                cat(3, 1L, "Interest", 3L),
                cat(4, 3L, "Bank", null),
                cat(5, null, "Mixed", 7L),
                cat(6, 5L, "A", 2L),
                cat(7, 5L, "B", 0L)));
    Map<Long, Categories.Kind> kinds = new java.util.HashMap<>();
    r.categories().forEach(c -> kinds.put(c.id(), c.kind()));
    assertEquals(Categories.Kind.INCOME, kinds.get(1L));
    assertEquals(Categories.Kind.INCOME, kinds.get(4L));
    assertEquals(Categories.Kind.EXPENSE, kinds.get(5L), "children disagree: default");
    assertEquals(1, r.tally().get(Adjustment.KIND_FROM_CHILDREN));
    assertEquals(1, r.tally().get(Adjustment.KIND_DEFAULT_EXPENSE));
    assertEquals(1, r.tally().get(Adjustment.KIND_DIFFERS_FROM_PARENT));
    assertEquals(2, r.typeCounts().get(new Categories.TypeCount(0, 7L)));
    assertEquals(1, r.typeCounts().get(new Categories.TypeCount(2, -1L)));
  }

  @Test
  void rootWithUnknownTypeAndNoTypedChildrenDefaultsToExpense() {
    var r = Categories.transform(List.of(cat(1, null, "A", 9L), cat(2, 1L, "B", null)));
    assertEquals(Categories.Kind.EXPENSE, r.categories().get(0).kind());
    assertEquals(Categories.Kind.EXPENSE, r.categories().get(1).kind());
    assertEquals(1, r.tally().get(Adjustment.KIND_DEFAULT_EXPENSE));
    assertEquals(1, r.tally().get(Adjustment.KIND_FROM_PARENT));
  }

  static Transactions.Row trn(long id, Long acct, String amt, long flags) {
    return new Transactions.Row(
        id, acct, "2001-01-01T00:00:00", amt, null, -1L, null, flags, 1L, -1L);
  }

  @Test
  void transferIsLinkedWhetherMoneyListsOneOrBothDirections() {
    var rows =
        List.of(trn(1, 1L, "-5", 0), trn(2, 2L, "5", 0), trn(3, 1L, "-7", 0), trn(4, 2L, "7", 0));
    var r =
        Transactions.transform(
            rows,
            List.of(),
            List.of(
                new Transactions.XferLink(1, 2),
                new Transactions.XferLink(3, 4),
                new Transactions.XferLink(4, 3)),
            java.util.Set.of(1L, 2L),
            java.util.Set.of(),
            java.util.Set.of());
    assertEquals(2, r.transferPairs());
    assertEquals(0, r.splits().size(), "transfers carry no split");
  }

  @Test
  void childThatIsAlsoAParentLeavesItsOwnChildrenOrphaned() {
    var rows = List.of(trn(1, 1L, "-10", 0), trn(2, 1L, "-10", 0), trn(3, 1L, "-10", 0));
    var r =
        Transactions.transform(
            rows,
            List.of(new Transactions.SplitLink(2, 1, 0), new Transactions.SplitLink(3, 2, 0)),
            List.of(),
            java.util.Set.of(1L),
            java.util.Set.of(),
            java.util.Set.of());
    assertEquals(1, r.txns().size());
    assertEquals(1, r.splitChildren());
    assertEquals(1, r.skipped());
    assertEquals(1, r.tally().get(Adjustment.SKIPPED_SPLIT_ORPHAN));
  }

  @Test
  void fractionalTransactionAmountStopsWithItsId() {
    var e =
        assertThrows(
            StepFailure.class,
            () ->
                Transactions.transform(
                    List.of(trn(42, 1L, "1.001", 0)),
                    List.of(),
                    List.of(),
                    java.util.Set.of(1L),
                    java.util.Set.of(),
                    java.util.Set.of()));
    assertEquals(
        io.github.seud0nym.moneyredux.importer.mny.Reason.AMOUNT_NOT_WHOLE_CENTS, e.reason());
  }

  @Test
  void flagBitsAndClearedCodesAreCountedOverAllRows() {
    var r =
        Transactions.transform(
            List.of(trn(1, 1L, "1", 0x100 | (1 << 14)), trn(2, null, "1", 0x100)),
            List.of(),
            List.of(),
            java.util.Set.of(1L),
            java.util.Set.of(),
            java.util.Set.of());
    assertEquals(Map.of(8, 2, 14, 1), r.flagBits());
    assertEquals(Map.of(1L, 2), r.clearedCodes());
  }

  @Test
  void balanceComponentsExplainADifferenceWithoutAmountsLeaving() {
    var rows =
        List.of(
            trn(1, 1L, "10.00", 0),
            trn(2, 1L, "5.00", MoneyValues.GRFTT_VOID),
            trn(3, 1L, "7.00", 1L << 14),
            trn(4, 1L, "3.00", 1L << 5));
    var r =
        Transactions.transform(
            rows,
            List.of(),
            List.of(),
            java.util.Set.of(1L),
            java.util.Set.of(),
            java.util.Set.of());
    var comps = BalanceComponents.compute(rows, List.of(), r, LocalDate.of(2100, 1, 1)).get(1L);
    var voidKey = new BalanceComponents.Key(BalanceComponents.Component.VOID, -1);
    var exclKey = new BalanceComponents.Key(BalanceComponents.Component.SKIPPED_EXCLUDED, -1);
    var bit5 = new BalanceComponents.Key(BalanceComponents.Component.STAGED_WITH_BIT, 5);
    assertEquals(500, comps.get(voidKey).cents);
    assertEquals(1, comps.get(exclKey).count);
    // Money counts the voided row: staged is 5.00 too low.
    assertEquals(
        BalanceComponents.Explains.ADD,
        BalanceComponents.explains(voidKey, comps.get(voidKey), -500));
    // Money leaves out bit-5 rows: staged is 3.00 too high.
    assertEquals(
        BalanceComponents.Explains.REMOVE, BalanceComponents.explains(bit5, comps.get(bit5), 300));
    assertEquals(
        BalanceComponents.Explains.NO,
        BalanceComponents.explains(exclKey, comps.get(exclKey), 300));
    assertEquals(
        BalanceComponents.Explains.NO, BalanceComponents.explains(voidKey, comps.get(voidKey), 0));
  }

  @Test
  void balanceInputIsParsedAsCsv() {
    assertEquals(
        List.of("Savings, joint", "1234.56"), BalanceCheck.csvFields("\"Savings, joint\",1234.56"));
    assertEquals(List.of("12", "-1,234.56"), BalanceCheck.csvFields("12,\"-1,234.56\""));
    assertEquals(List.of("Say \"hi\"", "1"), BalanceCheck.csvFields("\"Say \"\"hi\"\"\",1"));
    assertEquals(List.of("a", "b", "c"), BalanceCheck.csvFields("a,b,c"));
    assertEquals(null, BalanceCheck.csvFields("\"open,1"));
  }

  static Transactions.Row inv(long id, long acct, String amt, long act) {
    return new Transactions.Row(
        id,
        acct,
        "2001-01-01T00:00:00",
        amt,
        null,
        -1L,
        null,
        BalanceSearch.GRFTT_INVESTMENT,
        1L,
        -1L,
        -1L,
        -1L,
        act);
  }

  @Test
  void actRuleSearchFindsCodesThatFitAndRespectsMatchingAccounts() {
    // Accounts 1 and 2 are short by exactly their act-1 and act-2 rows; account 3 matches and has
    // act-3 rows only.
    var rows =
        List.of(
            inv(1, 1, "100", 1),
            inv(2, 1, "40", 2),
            inv(3, 1, "7", 5),
            inv(4, 2, "-30", 1),
            inv(5, 2, "10", 2),
            inv(6, 3, "9", 3),
            inv(7, 3, "0", 5));
    var r =
        Transactions.transform(
            rows,
            List.of(),
            List.of(),
            java.util.Set.of(1L, 2L, 3L),
            java.util.Set.of(),
            java.util.Set.of());
    var views = BalanceComponents.rowViews(rows, List.of(), r);
    // Investment rows are left out of cash; Money counted acts 1 and 2 in accounts 1 and 2, so
    // staging is short.
    var rules =
        BalanceSearch.actRules(
            Map.of(1L, -14000L, 2L, 2000L, 3L, 0L), BalanceSearch.actSums(views), 3);
    assertEquals(List.of(1L, 2L), rules.get(0).acts());
    assertEquals(List.of(1L, 2L), rules.get(0).explainedAccounts());
    assertEquals(2, rules.get(0).differing());
    rules.forEach(x -> assertTrue(!x.acts().contains(3L), "act 3 would break matching account 3"));
  }

  @Test
  void singleRowSearchFindsRowsThatExplainADifference() {
    var rows =
        List.of(
            trn(1, 1L, "12.34", 0),
            trn(2, 1L, "50.00", 0),
            trn(3, 1L, "-7.00", 1L << 14),
            trn(4, 1L, "12.34", 0));
    var r =
        Transactions.transform(
            rows,
            List.of(),
            List.of(),
            java.util.Set.of(1L),
            java.util.Set.of(),
            java.util.Set.of());
    var views = BalanceComponents.rowViews(rows, List.of(), r);
    var c = BalanceSearch.singleRows(Map.of(1L, 1234L), views);
    assertEquals(List.of(1L, 4L), c.stream().map(x -> x.row().htrn()).toList());
    assertEquals(BalanceComponents.Explains.REMOVE, c.get(0).explains());
    var add = BalanceSearch.singleRows(Map.of(1L, 700L), views);
    assertEquals(
        List.of(3L),
        add.stream().map(x -> x.row().htrn()).toList(),
        "excluded -7.00 would fix +7.00");
    assertEquals(BalanceComponents.Explains.ADD, add.get(0).explains());
  }

  @Test
  void valueSearchFindsTheQuantityEffectOfEachActivityCode() {
    // Account 1 bought 10 (act 1) and sold 4 (act 2) of security 7, priced 2.00: Money shows 12.00.
    var q =
        Map.of(
            new Investments.QtyKey(1, 7, 1),
            10_000_000L,
            new Investments.QtyKey(1, 7, 2),
            4_000_000L,
            new Investments.QtyKey(2, 7, 1),
            5_000_000L,
            new Investments.QtyKey(2, 7, 2),
            5_000_000L);
    var prices = List.of(new Investments.Price(7, LocalDate.of(2020, 1, 1), 2_000_000L));
    // Default signs are right: account 1 is worth 12.00, account 2 is sold out.
    var rules =
        ValueSearch.search(
            q,
            Map.of(1L, 1200L, 2L, 0L),
            Map.of(),
            prices,
            Map.of(),
            Map.of(),
            Investments.DEFAULT_SIGNS,
            Map.of(7L, 1L),
            3);
    assertTrue(rules.get(0).isDefault());
    assertEquals(2, rules.get(0).matchedAccounts().size());
    // If Money had treated act 2 as adding shares, the search finds that instead.
    var flipped =
        ValueSearch.search(
            q,
            Map.of(1L, 2800L, 2L, 2000L),
            Map.of(),
            prices,
            Map.of(),
            Map.of(),
            Investments.DEFAULT_SIGNS,
            Map.of(7L, 1L),
            3);
    assertEquals(0, flipped.get(0).matchedAccounts().size(), "default does not fit");
    assertEquals(Map.of(1L, 1, 2L, 1), flipped.get(1).signs());
    assertEquals(2, flipped.get(1).matchedAccounts().size());
  }

  @Test
  void valueSearchFindsSecurityTypesPricedPer100AndRejectsNegativeHoldings() {
    // Security 7 (type 4) is a bond: quantity 10,000 face value at price 98.50 per 100 is worth
    // 9,850.00.
    var q =
        Map.of(
            new Investments.QtyKey(1, 7, 1),
            10_000_000_000L,
            new Investments.QtyKey(2, 8, 2),
            5_000_000L); // account 2 only ever sold: negative holding
    var prices =
        List.of(
            new Investments.Price(7, LocalDate.of(2020, 1, 1), 98_500_000L),
            new Investments.Price(8, LocalDate.of(2020, 1, 1), 1_000_000L));
    var rules =
        ValueSearch.search(
            q,
            Map.of(1L, 985000L, 2L, 0L),
            Map.of(),
            prices,
            Map.of(),
            Map.of(),
            Investments.DEFAULT_SIGNS,
            Map.of(7L, 4L, 8L, 1L),
            3);
    assertEquals(
        0,
        rules.get(0).matchedAccounts().size(),
        "default: unit pricing, and account 2 is negative");
    var best = rules.get(1);
    assertEquals(java.util.Set.of(4L), best.per100Types());
    assertTrue(best.matchedAccounts().contains(1L));
    assertTrue(best.matchedAccounts().contains(2L), "found by making act 2 add or have no effect");
    assertEquals(
        null,
        ValueSearch.value(0, Map.of(8L, -1L), Map.of(8L, 1L)),
        "negative holding fails the account");
  }

  @Test
  void negativeHoldingsAreReportedNotStaged() {
    var invs =
        List.of(
            new Transactions.InvestmentTxn(
                1,
                1,
                LocalDate.of(2020, 1, 1),
                7L,
                2L,
                0,
                null,
                null,
                null,
                null,
                false,
                Transactions.GRFTT_INVESTMENT));
    var r =
        Investments.transform(
            List.of(new Investments.SecRow(7, "S", null, 1L, false)),
            List.of(),
            List.of(new Investments.DetailRow(1, 1.0, 5.0, null, -1L, null)),
            List.of(),
            invs,
            java.util.Set.of(1L),
            Investments.DEFAULT_SIGNS);
    assertEquals(0, r.holdings().size());
    assertEquals(List.of(new Investments.Holding(1, 7, -5_000_000L)), r.negativeHoldings());
    assertEquals(1, r.tally().get(Adjustment.HOLDING_NEGATIVE));
  }

  @Test
  void openingBalanceIsItsOwnComponent() {
    var rows = List.of(trn(1, 1L, "10.00", 0));
    var r =
        Transactions.transform(
            rows,
            List.of(),
            List.of(),
            java.util.Set.of(1L),
            java.util.Set.of(),
            java.util.Set.of());
    var comps = BalanceComponents.compute(rows, List.of(), r, null, Map.of(1L, 250000L, 2L, 0L));
    var k = new BalanceComponents.Key(BalanceComponents.Component.OPENING_BALANCE, -1);
    assertEquals(250000L, comps.get(1L).get(k).cents);
    assertEquals(
        BalanceComponents.Explains.REMOVE,
        BalanceComponents.explains(k, comps.get(1L).get(k), 250000L));
    assertTrue(!comps.containsKey(2L), "zero opening balances are not listed");
  }

  @Test
  void everyShareActivityCodeMovesTheHolding() {
    // One synthetic row per activity code, 1 share each (x1e6), all in account 7, security 1.
    Map<Investments.QtyKey, Long> q = new java.util.HashMap<>();
    long[] codes = {
      1, 2, 3, 4, 6, 7, 8, 9, 10, 12, 13, 21, 22, 24, 25, 26, 27, 28, 29, 32, 33, 34, 35
    };
    for (long c : codes) {
      q.put(new Investments.QtyKey(7, 1, c), 1_000_000L);
    }
    // adds 1 9 10 12 27 28 29 32 22 35 (10), removes 2 13 33 21 34 (5)
    assertEquals(5_000_000L, Investments.holdings(q, Investments.DEFAULT_SIGNS).get(7L).get(1L));
    for (long none : new long[] {3, 4, 6, 7, 8, 24, 25, 26}) {
      assertEquals(0, Investments.DEFAULT_SIGNS.getOrDefault(none, 0), "code moves no shares");
    }
  }

  @Test
  void payeeNameVariationsKeepTheirParent() {
    var r =
        Payees.transform(
            List.of(
                new Payees.Row(7, "P", null, false),
                new Payees.Row(47, "Alias A", 7L, true),
                new Payees.Row(48, "Alias B", -1L, true),
                new Payees.Row(49, "Self", 49L, false),
                new Payees.Row(50, "Orphan", 999L, true)));
    assertEquals(
        List.of(-1L, 7L, -1L, -1L, -1L),
        r.payees().stream().map(p -> p.parentId() == null ? -1L : p.parentId()).toList());
    assertEquals(
        List.of(false, true, true, false, true),
        r.payees().stream().map(Payees.Payee::hidden).toList());
    assertEquals(2, r.tally().get(Adjustment.PARENT_DANGLING), "self and unknown parents dropped");
    assertEquals(3, r.tally().get(Adjustment.HIDDEN_KEPT));
  }

  @Test
  void classificationSlotIsCtidAndCategoryDimensionHasNone() {
    List<Classifications.Row> ct =
        List.of(
            new Classifications.Row(0, "Category", -264437773L, 0L),
            new Classifications.Row(1, "One", -1L, 1L),
            new Classifications.Row(2, "Two", -1L, 2L),
            new Classifications.Row(3, "Two again", -1L, 2L));
    assertEquals(Map.of(1L, 1L, 2L, 2L), Classifications.slots(ct));
    assertEquals(
        Set.of(1L, 2L, 3L),
        Classifications.classificationIds(ct),
        "a second classification with a taken slot still owns its values");
    var r = Classifications.transform(ct, List.of());
    assertEquals(
        java.util.Arrays.asList(null, 1L, 2L, null),
        r.classifications().stream().map(Classifications.Classification::slot).toList());
    assertEquals(1, r.tally().get(Adjustment.CLASSIFICATION_SLOT_DUPLICATE));
  }

  @Test
  void classificationValuesAreFoundByHctWithTheirSubValues() {
    // CT 0 is Money's categories; CT 1 and 2 are the two classifications.
    var r =
        Categories.transform(
            List.of(
                new Categories.Row(130, null, "INCOME", -1L, false, 0L),
                new Categories.Row(131, 130L, "Wages", 2L, false, 0L),
                new Categories.Row(140, null, "Untyped childless category", -1L, false, 0L),
                new Categories.Row(274, null, "Top Level", -1L, false, 1L),
                new Categories.Row(275, 274L, "Sub Level", -1L, false, 1L),
                new Categories.Row(276, null, "Class", -1L, false, 2L),
                new Categories.Row(277, 274L, "Other classification's child", -1L, false, 2L),
                new Categories.Row(278, 279L, "Loop A", -1L, false, 1L),
                new Categories.Row(279, 278L, "Loop B", -1L, false, 1L)),
            Set.of(0L, 1L, 2L),
            Set.of(1L, 2L));
    assertEquals(
        List.of(130L, 140L, 131L),
        r.categories().stream().map(Categories.Category::id).toList(),
        "an untyped childless row of CT 0 stays a category");
    assertEquals(
        List.of(
            new Categories.ClassValue(274, "Top Level", 1L, null),
            new Categories.ClassValue(275, "Sub Level", 1L, 274L),
            new Categories.ClassValue(276, "Class", 2L, null),
            new Categories.ClassValue(277, "Other classification's child", 2L, null),
            new Categories.ClassValue(278, "Loop A", 1L, null),
            new Categories.ClassValue(279, "Loop B", 1L, 278L)),
        r.classValues());
    assertEquals(1, r.tally().get(Adjustment.PARENT_DANGLING), "parent in another classification");
    assertEquals(1, r.tally().get(Adjustment.PARENT_CYCLE));
    assertEquals(6, r.tally().get(Adjustment.MOVED_TO_CLASSIFICATION_VALUE));
  }

  private static List<Long> groupings(Categories.Result r) {
    return r.categories().stream()
        .filter(Categories.Category::grouping)
        .map(Categories.Category::id)
        .toList();
  }

  @Test
  void moneysTwoHeadingsAreFoundByTheirTypeAndPlaceNotTheirName() {
    var r =
        Categories.transform(
            List.of(
                new Categories.Row(1, null, "CANARY_IN", -1L, false, 0L),
                new Categories.Row(2, -1L, "CANARY_OUT", -1L, false, 0L),
                new Categories.Row(3, 1L, "Wages", 2L, false, 0L),
                new Categories.Row(4, 2L, "Food", 0L, false, 0L),
                new Categories.Row(5, 4L, "No type of its own", -1L, false, 0L),
                new Categories.Row(6, 99L, "Parent missing", -1L, false, 0L),
                new Categories.Row(7, null, "INCOME", 2L, false, 0L),
                new Categories.Row(8, null, "Null type", null, false, 0L),
                new Categories.Row(9, null, "Classification value", -1L, false, 1L)),
            Set.of(0L, 1L),
            Set.of(1L));
    assertEquals(List.of(1L, 2L), groupings(r));
    assertEquals(2, r.tally().get(Adjustment.CATEGORY_GROUPING));
    assertEquals(8, r.categories().size(), "a heading is staged like any category");
  }

  @Test
  void moneysHeadingsAreFoundWithoutTheDimensionColumn() {
    var r =
        Categories.transform(
            List.of(
                cat(1, null, "CANARY_OUT", -1L), cat(2, 1L, "Food", 0L), cat(3, null, "V", -1L)));
    assertEquals(List.of(1L), groupings(r));
    assertEquals(1, r.classValues().size(), "childless: a classification value, as before");
  }

  @Test
  void namesUnderAHeadingAreFreeAtTheTopLevelOfTheirKind() {
    var r =
        Categories.transform(
            List.of(
                cat(1, null, "CANARY_IN", -1L),
                cat(2, null, "CANARY_OUT", -1L),
                cat(3, 1L, "Other", 2L),
                cat(4, 2L, "Other", 0L),
                cat(5, 99L, "Fees", 0L),
                cat(6, 2L, "fees", 0L),
                cat(7, 2L, "CANARY_OUT", 0L),
                cat(8, 6L, "Fees", 0L)));
    Map<Long, String> names = new java.util.HashMap<>();
    r.categories().forEach(c -> names.put(c.id(), c.name()));
    assertEquals("Other", names.get(3L));
    assertEquals("Other", names.get(4L), "the same name once in each kind");
    assertEquals("Fees", names.get(5L));
    assertEquals("fees (2)", names.get(6L), "beside one whose parent is missing");
    assertEquals("CANARY_OUT", names.get(7L), "a heading's own name is free under it");
    assertEquals("Fees", names.get(8L));
    assertEquals(1, r.tally().get(Adjustment.NAME_DUPLICATE_RENAMED));
  }
}
