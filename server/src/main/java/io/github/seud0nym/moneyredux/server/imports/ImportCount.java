package io.github.seud0nym.moneyredux.server.imports;

import java.util.Locale;

/** What a Money import counts: logged, returned and stored in {@code import_run.counts_json}. */
public enum ImportCount {
  INSTITUTION,
  /** Hidden in Money; imported, but the app has no hidden flag for institutions. */
  INSTITUTION_HIDDEN_NOT_STORED,
  ACCOUNT,
  /** A Money limit on an account that is not a credit card: its meaning is not known. */
  ACCOUNT_LIMIT_DROPPED,
  /** An account whose kind has no account group in the map given. */
  ACCOUNT_WITHOUT_GROUP,
  /** An opening-balance transaction (D8), one per account with a non-zero opening balance. */
  OPENING_TXN,
  PAYEE,
  /** A hidden Money name variation, imported as an exact alias of its payee. */
  PAYEE_ALIAS,
  /** A name variation with its payee's own name (ignoring case): nothing to add. */
  PAYEE_ALIAS_SAME_AS_NAME,
  /** A name variation repeated under the same payee: added once. */
  PAYEE_ALIAS_REPEATED,
  CATEGORY,
  /** A staged category whose id is also a classification value. */
  CATEGORY_SKIPPED_CLASSIFICATION,
  /** A sub-category whose staged kind differs from its parent's: it takes the parent's. */
  CATEGORY_KIND_FROM_PARENT,
  CLASSIFICATION,
  /** A staged classification with no slot (Money's category dimension): not a classification. */
  CLASSIFICATION_WITHOUT_SLOT,
  CLASSIFICATION_VALUE,
  /** A value with no staged classification, given the classification of the slot it is used in. */
  CLASSIFICATION_VALUE_FROM_SLOT,
  TXN,
  /** Split lines, synthesised transfer lines included, opening lines not. */
  TXN_SPLIT,
  /** The one line given to each side of a transfer, which staging stores without lines. */
  TRANSFER_SPLIT_SYNTHESISED,
  TRANSFER_PAIR,
  /** A transfer between a split line and a whole transaction. */
  SPLIT_TRANSFER_PAIR,
  TXN_CLASSIFICATION,
  SPLIT_CLASSIFICATION;

  /** The key in {@code counts_json} and in the log. */
  public String key() {
    return name().toLowerCase(Locale.ROOT);
  }
}
