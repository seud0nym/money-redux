package io.github.seud0nym.moneyredux.server;

/**
 * What goes over the WebSocket to every window when a request changes data, so other windows can
 * read it again: {@code {"type":"change","entity":"schedule","uid":"...","action":"updated"}}. It
 * names the row only, never its content.
 *
 * @param entity what changed: {@code schedule}, {@code account}, {@code transaction}, {@code
 *     security}, {@code payee}, {@code category}, {@code statement} or {@code book} (its name). A
 *     transaction is of any sort, an investment transaction or a valuation among them; one message
 *     stands for the write, whatever other rows it took along (the other side of a transfer, the
 *     cash of an investment). A change to a statement can also change the cleared state of its
 *     account's transactions, and add or delete those it enters itself. A merge deletes one payee
 *     or category and updates the other
 * @param action {@code created}, {@code updated} or {@code deleted}
 */
public record ChangeMessage(String type, String entity, String uid, String action) {

  /** The WebSocket message type. */
  static final String WS_TYPE = "change";

  static final String SCHEDULE = "schedule";
  static final String ACCOUNT = "account";
  static final String TRANSACTION = "transaction";
  static final String SECURITY = "security";
  static final String PAYEE = "payee";
  static final String CATEGORY = "category";
  static final String STATEMENT = "statement";
  static final String BOOK = "book";
  static final String CREATED = "created";
  static final String UPDATED = "updated";
  static final String DELETED = "deleted";

  static ChangeMessage of(String entity, String uid, String action) {
    return new ChangeMessage(WS_TYPE, entity, uid, action);
  }
}
