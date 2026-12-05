package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.util.Locale;

/** Values of {@code account.kind} in the staging schema. */
public enum AccountKind {
    BANK, CREDIT_CARD, CASH, ASSET, LIABILITY, LOAN, INVESTMENT;

    public String sql() {
        return name().toLowerCase(Locale.ROOT);
    }

    /**
     * Money's {@code ACCT.at} code to a kind, or null if the code is not known. <b>(unverified)</b>: from the Money
     * schema as other readers document it; the extractor logs a count per code so the mapping can be checked.
     */
    public static AccountKind fromMoneyType(long at) {
        return switch ((int) at) {
            case 0 -> BANK;
            case 1 -> CREDIT_CARD;
            case 2 -> CASH;
            case 3 -> ASSET;
            case 4 -> LIABILITY;
            case 5 -> INVESTMENT;
            case 6 -> LOAN;
            default -> null;
        };
    }
}
