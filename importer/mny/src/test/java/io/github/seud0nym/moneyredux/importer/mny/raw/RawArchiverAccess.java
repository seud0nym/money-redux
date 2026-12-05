package io.github.seud0nym.moneyredux.importer.mny.raw;

import com.healthmarketscience.jackcess.DataType;

/** Exposes package-private helpers to tests in other packages. */
public final class RawArchiverAccess {
    private RawArchiverAccess() {
    }

    public static String sqliteType(DataType t) {
        return RawArchiver.sqliteType(t);
    }
}
