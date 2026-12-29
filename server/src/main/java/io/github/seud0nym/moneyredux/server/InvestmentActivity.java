package io.github.seud0nym.moneyredux.server;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The investment activities that can be entered and changed in the app, with what each does and the
 * figures it has (docs/schema-design.md, 3.5 and D24). The others, short sales and transfers of
 * shares, come only from a Money import. {@link Holdings} has every activity's effect on a holding.
 */
enum InvestmentActivity {
  BUY(Cash.OUT, Figures.TRADE, true),
  SELL(Cash.IN, Figures.TRADE, true),
  DIVIDEND(Cash.IN, Figures.TOTAL, false),
  INTEREST(Cash.IN, Figures.TOTAL, false),
  OTHER_INCOME(Cash.IN, Figures.TOTAL, false),
  OTHER_EXPENSE(Cash.OUT, Figures.TOTAL, false),
  RETURN_OF_CAPITAL(Cash.IN, Figures.TOTAL, true),
  REINVEST_DIVIDEND(Cash.NONE, Figures.TRADE, true),
  REINVEST_INTEREST(Cash.NONE, Figures.TRADE, true),
  ADD_SHARES(Cash.NONE, Figures.QUANTITY_AND_TOTAL, true),
  REMOVE_SHARES(Cash.NONE, Figures.QUANTITY, true),
  CAP_GAIN_UNTAXED(Cash.IN, Figures.TOTAL, false),
  CAP_GAIN_TAPERED(Cash.IN, Figures.TOTAL, false),
  CAP_GAIN_TAXED(Cash.IN, Figures.TOTAL, false),
  REINVEST_CAP_GAIN_UNTAXED(Cash.NONE, Figures.TRADE, true),
  REINVEST_CAP_GAIN_TAPERED(Cash.NONE, Figures.TRADE, true),
  REINVEST_CAP_GAIN_TAXED(Cash.NONE, Figures.TRADE, true);

  /** Where an activity's total goes: into or out of an account, or nowhere. */
  enum Cash {
    IN,
    OUT,
    NONE
  }

  /** The figures an activity has. Any other is refused. */
  enum Figures {
    /** Quantity, price and total, and perhaps a commission. */
    TRADE,
    /** Quantity and total, and perhaps the price. */
    QUANTITY_AND_TOTAL,
    QUANTITY,
    TOTAL
  }

  private static final Map<String, InvestmentActivity> BY_CODE = new HashMap<>();

  static {
    for (InvestmentActivity a : values()) {
      BY_CODE.put(a.code(), a);
    }
  }

  private final Cash cash;
  private final Figures figures;
  private final boolean needsSecurity;

  InvestmentActivity(Cash cash, Figures figures, boolean needsSecurity) {
    this.cash = cash;
    this.figures = figures;
    this.needsSecurity = needsSecurity;
  }

  /** The activity stored as {@code code}, or null if it cannot be entered in the app. */
  static InvestmentActivity of(String code) {
    return BY_CODE.get(code);
  }

  /** As the database and the API name it. */
  String code() {
    return name().toLowerCase(Locale.ROOT);
  }

  boolean needsSecurity() {
    return needsSecurity;
  }

  boolean movesCash() {
    return cash != Cash.NONE;
  }

  boolean hasQuantity() {
    return figures != Figures.TOTAL;
  }

  boolean mayHavePrice() {
    return figures == Figures.TRADE || figures == Figures.QUANTITY_AND_TOTAL;
  }

  boolean needsPrice() {
    return figures == Figures.TRADE;
  }

  boolean mayHaveCommission() {
    return figures == Figures.TRADE;
  }

  boolean hasTotal() {
    return figures != Figures.QUANTITY;
  }

  /** The total signed as the account the cash is in sees it. */
  long signed(long totalCents) {
    return cash == Cash.OUT ? -totalCents : totalCents;
  }
}
