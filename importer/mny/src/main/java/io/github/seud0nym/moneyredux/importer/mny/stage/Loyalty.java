package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** PGM and AWD rows to staging loyalty programs and awards. Pure. Membership numbers (PGM.mNum) are not staged. */
public final class Loyalty {

    public record ProgramRow(long hpgm, Long pgmt, String name, Long unitt, boolean closed, Double periodExpire,
                             String memo, String url) { }

    public record AwardRow(long hawd, long hpgm, Long lHacct, Long awdt, String dt, Double units, String memo,
                           boolean expireEntered, String dtExpire) { }

    public record Program(long id, String name, boolean closed, String memo, String url, Long srcType, Long srcUnit,
                          Double srcPeriodExpire) { }

    public record Award(long id, long programId, Long accountId, LocalDate awardedOn, long unitsE6, String memo,
                        LocalDate expiresOn, boolean expireEntered, Long srcType) { }

    public record Result(List<Program> programs, List<Award> awards, int programRows, int awardRows, int awardsSkipped,
                         Tally tally, Map<Long, Integer> awardTypes) { }

    private Loyalty() {
    }

    public static Result transform(List<ProgramRow> programRows, List<AwardRow> awardRows, Set<Long> accountIds) {
        Tally tally = new Tally();
        Set<Long> ids = new HashSet<>();
        List<Program> programs = new ArrayList<>();
        List<ProgramRow> ps = new ArrayList<>(programRows);
        ps.sort(Comparator.comparingLong(ProgramRow::hpgm));
        for (ProgramRow r : ps) {
            if (!ids.add(r.hpgm())) {
                throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hpgm());
            }
            String name = MoneyValues.clean(r.name());
            if (name == null) {
                name = "Program " + r.hpgm();
                tally.add(Adjustment.NAME_MISSING);
            }
            programs.add(new Program(r.hpgm(), name, r.closed(), r.memo(), r.url(), r.pgmt(), r.unitt(),
                    r.periodExpire()));
        }

        Set<Long> awardIds = new HashSet<>();
        Map<Long, Integer> types = new TreeMap<>();
        List<Award> awards = new ArrayList<>();
        int skipped = 0;
        List<AwardRow> as = new ArrayList<>(awardRows);
        as.sort(Comparator.comparingLong(AwardRow::hawd));
        for (AwardRow r : as) {
            if (!awardIds.add(r.hawd())) {
                throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hawd());
            }
            types.merge(r.awdt() == null ? -1L : r.awdt(), 1, Integer::sum);
            if (!ids.contains(r.hpgm())) {
                tally.add(Adjustment.SKIPPED_PROGRAM_MISSING);
                skipped++;
                continue;
            }
            LocalDate on = MoneyValues.usableDate(r.dt());
            if (on == null) {
                tally.add(Adjustment.SKIPPED_DATE_UNUSABLE);
                skipped++;
                continue;
            }
            Long account = null;
            if (r.lHacct() != null && r.lHacct() != -1) {
                if (accountIds.contains(r.lHacct())) {
                    account = r.lHacct();
                } else {
                    tally.add(Adjustment.ACCOUNT_DANGLING);
                }
            }
            long unitsE6 = 0;
            if (r.units() != null) {
                BigDecimal exact = BigDecimal.valueOf(r.units()).movePointRight(6);
                BigDecimal rounded = exact.setScale(0, RoundingMode.HALF_EVEN);
                if (exact.compareTo(rounded) != 0) {
                    tally.add(Adjustment.UNITS_ROUNDED);
                }
                unitsE6 = rounded.longValueExact();
            }
            awards.add(new Award(r.hawd(), r.hpgm(), account, on, unitsE6, r.memo(),
                    MoneyValues.usableDate(r.dtExpire()), r.expireEntered(), r.awdt()));
        }
        return new Result(programs, awards, programRows.size(), awardRows.size(), skipped, tally, types);
    }
}
