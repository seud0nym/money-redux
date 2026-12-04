package io.github.seud0nym.moneyredux.importer.mny.stage;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Structure counts for rows with the unknown grftt bits. Synthetic rows only. */
class FlagProfileTest {

    private static Transactions.Row row(long htrn, Long hacct, String dt, String amt, long grftt) {
        return new Transactions.Row(htrn, hacct, dt, amt, null, -1L, "CANARY memo", grftt, 0L, -1L);
    }

    @Test
    void countsWhatElseIsTrueOfFlaggedRows() {
        long b17 = 1L << 17;
        long b18 = 1L << 18;
        var rows = List.of(
                row(1, 5L, "2020-01-01T00:00:00", "-10.00", b17 | (1L << 21)),
                row(2, null, "2099-01-01T00:00:00", "0.00", b17),
                row(3, 6L, "2020-01-01T00:00:00", "10.00", b17),
                row(4, 5L, "2020-01-01T00:00:00", "5.00", b18),
                row(5, 5L, "2020-01-01T00:00:00", "5.00", 0));
        var r = FlagProfile.profile(rows, List.of(new Transactions.SplitLink(4, 5, 0)),
                List.of(new Transactions.XferLink(1, 3)), Set.of(5L), List.of(2L), Set.of(1L), LocalDate.of(2026, 1, 1));
        Map<FlagProfile.Feature, Integer> f17 = r.features().get(17);
        assertEquals(1, f17.get(FlagProfile.Feature.NO_ACCOUNT));
        assertEquals(1, f17.get(FlagProfile.Feature.UNSTAGED_ACCOUNT));
        assertEquals(1, f17.get(FlagProfile.Feature.FUTURE));
        assertEquals(1, f17.get(FlagProfile.Feature.ZERO_AMOUNT));
        assertEquals(2, f17.get(FlagProfile.Feature.TRANSFER));
        assertEquals(2, f17.get(FlagProfile.Feature.TRANSFER_PARTNER_SAME_BIT));
        assertEquals(1, f17.get(FlagProfile.Feature.BILL_TEMPLATE));
        assertEquals(1, f17.get(FlagProfile.Feature.BILL_PAYMENT));
        assertEquals(3, f17.get(FlagProfile.Feature.HAS_MEMO));
        assertEquals(Map.of(21, 1), r.coBits().get(17));
        assertEquals(1, r.features().get(18).get(FlagProfile.Feature.SPLIT_CHILD));
        assertNull(r.features().get(19), "no row has bit 19");
    }
}
