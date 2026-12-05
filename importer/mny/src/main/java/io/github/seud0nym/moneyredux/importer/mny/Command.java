package io.github.seud0nym.moneyredux.importer.mny;

/** Extractor subcommands. */
public enum Command {
    /** Copy the Money file, open it read-only and archive every table into raw.sqlite. */
    RAW,
    /** Build staging.sqlite from an existing raw.sqlite. */
    STAGE,
    /** RAW then STAGE. */
    EXTRACT,
    /** List the columns of raw tables: names, types and counts only. */
    COLUMNS
}
