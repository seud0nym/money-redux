package io.github.seud0nym.moneyredux.importer.mny;

/** Pipeline steps, reported when something fails. */
public enum Step {
  ARGS,
  LOG_SETUP,
  COPY,
  OPEN,
  LIST_TABLES,
  READ_TABLE,
  WRITE_RAW,
  VERIFY,
  PUBLISH,
  READ_RAW,
  TRANSFORM,
  WRITE_STAGING,
  CHECK,
  REPORT,
  CLEANUP,
  UNKNOWN
}
