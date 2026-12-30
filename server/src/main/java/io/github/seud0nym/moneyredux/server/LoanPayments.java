package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import io.github.seud0nym.moneyredux.server.db.tables.Account;
import io.github.seud0nym.moneyredux.server.db.tables.Txn;
import io.github.seud0nym.moneyredux.server.db.tables.TxnSplit;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.jooq.DSLContext;

/**
 * The whole payment behind each transaction of a loan account, whose own amount is only what the
 * payment takes off the loan (importer/mny/docs/money-notes.md, Loans).
 *
 * <ul>
 *   <li>A payment recorded in the loan account alone has a line for the payment and negative lines
 *       for the interest and any charges in it. The whole payment is the sum of the lines that take
 *       something off the loan.
 *   <li>A payment made from another account is one line here, the principal, transferred from a
 *       transaction there that also has the interest and charges. The whole payment is the
 *       principal and those lines. When that transaction has several lines to the loan (an extra
 *       payment with the regular one), the interest and charges belong to the first.
 * </ul>
 */
final class LoanPayments {

  /** The kind of account whose rows have a payment. */
  static final String LOAN = "loan";

  /** A line of a loan transaction, and whether it is a transfer. */
  private record OwnLine(long cents, boolean transfer) {}

  /** The one line of a loan transaction, and the account it is in. */
  private record Principal(long cents, long accountId, String currency) {}

  /**
   * A line of the transaction that pays, whose currency is {@code currency}.
   *
   * @param pays whether it is the other side of the loan transaction's line
   * @param transfer whether it moves money to another account or an investment
   * @param loanId the loan account it transfers to, or null
   */
  private record PayingLine(
      long cents, String currency, boolean pays, boolean transfer, Long loanId) {}

  private LoanPayments() {}

  /**
   * The whole payment, in cents, by transaction id. A transaction that pays nothing (interest
   * charged, more borrowed) has none, and nor does one whose payment cannot be told: made in
   * another currency, by a transaction that pays two loans and has interest or charges, or too
   * large for 64 bits.
   *
   * @param txnIds transactions of loan accounts, opening balances left out
   */
  static Map<Long, Long> of(DSLContext dsl, List<Long> txnIds) {
    Map<Long, Long> out = new HashMap<>();
    if (txnIds.isEmpty()) {
      return out;
    }
    Map<Long, List<OwnLine>> own = new HashMap<>();
    dsl.select(TXN_SPLIT.TXN_ID, TXN_SPLIT.AMOUNT_CENTS, TXN_SPLIT.TRANSFER_SPLIT_ID)
        .from(TXN_SPLIT)
        .where(TXN_SPLIT.TXN_ID.in(txnIds))
        .fetch()
        .forEach(
            r ->
                own.computeIfAbsent(r.value1(), _ -> new ArrayList<>())
                    .add(new OwnLine(r.value2(), r.value3() != null)));
    List<Long> transfers = new ArrayList<>();
    own.forEach(
        (txnId, lines) -> {
          if (lines.size() == 1 && lines.getFirst().transfer()) {
            // Whatever its amount: a payment of interest alone moves nothing to the loan.
            transfers.add(txnId);
          } else {
            put(out, txnId, sum(lines.stream().map(OwnLine::cents).filter(c -> c > 0)));
          }
        });
    addTransfers(dsl, transfers, out);
    return out;
  }

  /** Adds the payments of transactions that are one line each, a transfer from another account. */
  private static void addTransfers(DSLContext dsl, List<Long> txnIds, Map<Long, Long> out) {
    if (txnIds.isEmpty()) {
      return;
    }
    TxnSplit own = TXN_SPLIT.as("own");
    Txn ownTxn = TXN.as("own_txn");
    Account ownAccount = ACCOUNT.as("own_account");
    TxnSplit other = TXN_SPLIT.as("other");
    Txn payingTxn = TXN.as("paying_txn");
    Account payingAccount = ACCOUNT.as("paying_account");
    TxnSplit line = TXN_SPLIT.as("line");
    TxnSplit target = TXN_SPLIT.as("target");
    Txn targetTxn = TXN.as("target_txn");
    Account targetAccount = ACCOUNT.as("target_account");
    Map<Long, Principal> principals = new HashMap<>();
    Map<Long, List<PayingLine>> lines = new HashMap<>();
    dsl.select(
            own.TXN_ID,
            own.AMOUNT_CENTS,
            ownAccount.ID,
            ownAccount.CURRENCY_CODE,
            other.ID,
            payingAccount.CURRENCY_CODE,
            line.ID,
            line.AMOUNT_CENTS,
            line.TRANSFER_SPLIT_ID,
            line.INVESTMENT_TXN_ID,
            targetAccount.ID,
            targetAccount.KIND)
        .from(own)
        .join(ownTxn)
        .on(ownTxn.ID.eq(own.TXN_ID))
        .join(ownAccount)
        .on(ownAccount.ID.eq(ownTxn.ACCOUNT_ID))
        .join(other)
        .on(other.ID.eq(own.TRANSFER_SPLIT_ID))
        .join(payingTxn)
        .on(payingTxn.ID.eq(other.TXN_ID))
        .join(payingAccount)
        .on(payingAccount.ID.eq(payingTxn.ACCOUNT_ID))
        .join(line)
        .on(line.TXN_ID.eq(other.TXN_ID))
        .leftJoin(target)
        .on(target.ID.eq(line.TRANSFER_SPLIT_ID))
        .leftJoin(targetTxn)
        .on(targetTxn.ID.eq(target.TXN_ID))
        .leftJoin(targetAccount)
        .on(targetAccount.ID.eq(targetTxn.ACCOUNT_ID))
        .where(own.TXN_ID.in(txnIds))
        .orderBy(own.TXN_ID, line.LINE_NO)
        .fetch()
        .forEach(
            r -> {
              long txnId = r.get(own.TXN_ID);
              principals.put(
                  txnId,
                  new Principal(
                      r.get(own.AMOUNT_CENTS),
                      r.get(ownAccount.ID),
                      r.get(ownAccount.CURRENCY_CODE)));
              lines
                  .computeIfAbsent(txnId, _ -> new ArrayList<>())
                  .add(
                      new PayingLine(
                          r.get(line.AMOUNT_CENTS),
                          r.get(payingAccount.CURRENCY_CODE),
                          r.get(line.ID).equals(r.get(other.ID)),
                          r.get(line.TRANSFER_SPLIT_ID) != null
                              || r.get(line.INVESTMENT_TXN_ID) != null,
                          LOAN.equals(r.get(targetAccount.KIND)) ? r.get(targetAccount.ID) : null));
            });
    principals.forEach(
        (txnId, p) -> {
          BigInteger payment = payment(p, lines.get(txnId));
          if (payment != null) {
            put(out, txnId, payment);
          }
        });
  }

  /**
   * The whole payment of which {@code p} came off the loan, or null when it cannot be told. Zero or
   * less when nothing was paid.
   */
  private static BigInteger payment(Principal p, List<PayingLine> lines) {
    BigInteger principal = BigInteger.valueOf(p.cents());
    List<PayingLine> charges = lines.stream().filter(l -> !l.transfer()).toList();
    List<PayingLine> toLoans = lines.stream().filter(l -> l.loanId() != null).toList();
    BigInteger charged = sum(charges.stream().map(PayingLine::cents));
    // With more money in than out (a pay that a loan payment is taken from), the other lines are
    // about that money, not the loan. A fee refunded in a payment leaves it money out.
    if (charges.isEmpty()
        || sum(toLoans.stream().map(PayingLine::cents)).add(charged).signum() >= 0) {
      return principal;
    }
    if (toLoans.stream().anyMatch(l -> l.loanId() != p.accountId())) {
      return null;
    }
    if (!toLoans.getFirst().pays()) {
      return principal;
    }
    if (!charges.getFirst().currency().equals(p.currency())) {
      return null;
    }
    return principal.subtract(charged);
  }

  private static BigInteger sum(Stream<Long> cents) {
    return cents.map(BigInteger::valueOf).reduce(BigInteger.ZERO, BigInteger::add);
  }

  /**
   * Adds a payment, if anything was paid. One too large for the API is left out, not an error: the
   * payment is only shown, and must not keep the account's other rows from being read.
   */
  private static void put(Map<Long, Long> out, long txnId, BigInteger payment) {
    if (payment.signum() > 0 && payment.bitLength() < Long.SIZE) {
      out.put(txnId, payment.longValue());
    }
  }
}
