package io.github.seud0nym.moneyredux.server;

import org.jooq.DSLContext;

/** Investment transactions entered as the API does it, for tests in other packages. */
public final class InvestmentEntries {

  private final DSLContext dsl;

  public InvestmentEntries(DSLContext dsl) {
    this.dsl = dsl;
  }

  /**
   * Enters a buy or a sale of whole units, in AUD and without a commission.
   *
   * @param cashAccountUid null for the default
   * @return its uid
   */
  public String trade(
      String accountUid,
      String activity,
      String on,
      String securityUid,
      long units,
      long priceCents,
      String cashAccountUid) {
    return dsl.transactionResult(
        tx ->
            new InvestmentTxnStore(tx.dsl())
                .create(
                    accountUid, input(activity, on, securityUid, units, priceCents, cashAccountUid))
                .uid());
  }

  /** Changes a buy or a sale to these figures. */
  public void change(
      String uid,
      String activity,
      String on,
      String securityUid,
      long units,
      long priceCents,
      String cashAccountUid) {
    dsl.transaction(
        tx -> {
          InvestmentTxnStore store = new InvestmentTxnStore(tx.dsl());
          store.update(
              uid,
              store.get(uid).version(),
              input(activity, on, securityUid, units, priceCents, cashAccountUid),
              null);
        });
  }

  public void delete(String uid) {
    dsl.transaction(
        tx -> {
          InvestmentTxnStore store = new InvestmentTxnStore(tx.dsl());
          store.delete(uid, store.get(uid).version(), null);
        });
  }

  private static InvestmentTxnInput input(
      String activity,
      String on,
      String securityUid,
      long units,
      long priceCents,
      String cashAccountUid) {
    return new InvestmentTxnInput(
        null,
        on,
        activity,
        securityUid,
        Math.multiplyExact(units, 100_000_000L),
        Math.multiplyExact(priceCents, 100_000_000L),
        "AUD",
        null,
        Math.multiplyExact(units, priceCents),
        "AUD",
        cashAccountUid,
        "CANARY_INVESTED",
        null,
        false);
  }
}
