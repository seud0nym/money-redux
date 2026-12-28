package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;

import io.github.seud0nym.moneyredux.server.InvestmentsHandler.AccountHoldings;
import io.github.seud0nym.moneyredux.server.InvestmentsHandler.Holding;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiResponse;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jooq.DSLContext;

/**
 * {@code GET /api/portfolio}: the open investment accounts combined, with each security's share and
 * gain. It adds up what {@link InvestmentsHandler#read} gives for each account, so its figures
 * agree with the investments page; the arithmetic is in {@link Holdings}.
 */
final class PortfolioHandler {

  static final String PATH = "/api/portfolio";

  private PortfolioHandler() {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getPortfolio",
      summary =
          "The open investment accounts as one portfolio, with each security's share and gain",
      description =
          "Combines the open investment accounts that are not value-only. A security held in several"
              + " of them is one entry, with its quantity (short positions netted in), market value"
              + " and cost basis added up. Cash is the accounts' own balances and those of their"
              + " linked cash accounts, each counted once. An entry that cannot be valued in the base"
              + " currency, or is negative, is listed with the reason in leftOut and is not in the"
              + " total or the shares. Value-only accounts are only counted and valued beside them."
              + " The gain is since purchase, against average cost: it is not annualised and leaves"
              + " out dividends and realised gains.",
      tags = {"Investments"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = Portfolio.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    // One read transaction: one snapshot for the base currency and the accounts.
    LocalDate today = LocalDate.now(ctx.appData(ServerApp.CLOCK));
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> read(tx.dsl(), today)));
  }

  private static Portfolio read(DSLContext dsl, LocalDate today) {
    String base = baseCurrency(dsl);
    if (base == null) {
      throw new ApiException(409, ErrorCode.NO_BASE_CURRENCY, Map.of());
    }
    return portfolio(base, InvestmentsHandler.read(dsl, today));
  }

  private static String baseCurrency(DSLContext dsl) {
    return dsl.select(BOOK.BASE_CURRENCY_CODE).from(BOOK).fetchOne(BOOK.BASE_CURRENCY_CODE);
  }

  /**
   * The accounts as listed, each holding with its share of the portfolio's total. Those of one
   * security add up to its share in the portfolio, but for their rounding. In a book with no base
   * currency there is no total, and no shares.
   */
  static List<InvestmentAccount> withShares(DSLContext dsl, List<AccountHoldings> all) {
    String base = baseCurrency(dsl);
    if (base == null) {
      return all.stream().map(AccountHoldings::account).toList();
    }
    Portfolio portfolio = portfolio(base, all);
    Set<String> counted = new HashSet<>();
    for (PortfolioSecurity s : portfolio.securities()) {
      if (s.leftOut() == null) {
        counted.add(s.securityUid());
      }
    }
    List<InvestmentAccount> accounts = new ArrayList<>();
    for (AccountHoldings a : all) {
      InvestmentAccount account = a.account();
      if (!account.closed() && !account.valueOnly()) {
        List<HoldingItem> shared = new ArrayList<>();
        for (Holding h : a.holdings()) {
          HoldingItem item = h.item();
          boolean inTotal = isAdded(h) && counted.contains(item.securityUid());
          shared.add(
              inTotal
                  ? item.withShare(share(item.marketValueCents(), portfolio.totalCents(), null))
                  : item);
        }
        account = account.withHoldings(shared);
      }
      accounts.add(account);
    }
    return accounts;
  }

  /**
   * If a holding is added to its security's position: one sold out is not. By the exact quantity,
   * as fractions that each round to 0 can add up to something.
   */
  private static boolean isAdded(Holding h) {
    return h.figures().exactQuantityE8().numerator().signum() != 0;
  }

  private static Portfolio portfolio(String base, List<AccountHoldings> all) {
    List<AccountHoldings> open = all.stream().filter(a -> !a.account().closed()).toList();
    List<AccountHoldings> counted = open.stream().filter(a -> !a.account().valueOnly()).toList();

    List<Position> positions = positions(counted);
    Map<String, Long> cash = cash(base, counted);

    List<Long> parts = new ArrayList<>();
    for (Position p : positions) {
      if (p.leftOut(base) == null) {
        parts.add(p.marketValue());
      }
    }
    cash.forEach(
        (currency, balance) -> {
          if (cashLeftOut(base, currency, balance) == null) {
            parts.add(balance);
          }
        });
    Long total = Holdings.sum(parts);

    return new Portfolio(
        base,
        counted.size(),
        total,
        positions.stream()
            .sorted(
                Comparator.comparing(
                        (Position p) -> p.leftOut(base) == null ? p.marketValue() : null,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(p -> p.item().securityName(), String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(p -> p.item().securityUid()))
            .map(p -> p.entry(base, total))
            .toList(),
        cash.entrySet().stream()
            .map(
                e -> {
                  LeftOut leftOut = cashLeftOut(base, e.getKey(), e.getValue());
                  return new PortfolioCash(
                      e.getKey(), e.getValue(), share(e.getValue(), total, leftOut), leftOut);
                })
            .toList(),
        valueOnly(base, open));
  }

  /** The securities held in the accounts, once each; one whose holdings net to nothing is not. */
  private static List<Position> positions(List<AccountHoldings> accounts) {
    Map<String, Position> bySecurity = new LinkedHashMap<>();
    for (AccountHoldings a : accounts) {
      for (Holding h : a.holdings()) {
        if (isAdded(h)) {
          bySecurity
              .computeIfAbsent(h.item().securityUid(), uid -> new Position(h))
              .add(h, a.account().currency());
        }
      }
    }
    return bySecurity.values().stream().filter(Position::isHeld).toList();
  }

  /** One security's holdings, being added up. */
  private static final class Position {

    /** Any one of the holdings, for what they have in common: the security. */
    private final Holding any;

    private final List<Long> values = new ArrayList<>();
    private final List<Long> costs = new ArrayList<>();
    private Holdings.ExactQuantity quantity;

    Position(Holding any) {
      this.any = any;
    }

    void add(Holding h, String accountCurrency) {
      Holdings.ExactQuantity more = h.figures().exactQuantityE8();
      quantity = quantity == null ? more : quantity.plus(more);
      values.add(h.item().marketValueCents());
      // The cost is in the account's currency: in another it says nothing about this security's.
      costs.add(h.item().currency().equals(accountCurrency) ? h.figures().costBasisCents() : null);
    }

    HoldingItem item() {
      return any.item();
    }

    Long marketValue() {
      return Holdings.sum(values);
    }

    boolean isHeld() {
      if (quantity.numerator().signum() == 0) {
        // The accounts' rounded values may still leave a cent or two.
        return false;
      }
      Long rounded = quantity.rounded();
      return rounded == null || Holdings.isHeld(rounded, marketValue());
    }

    LeftOut leftOut(String base) {
      Long value = marketValue();
      if (!item().currency().equals(base)) {
        return LeftOut.OTHER_CURRENCY;
      }
      if (quantity.numerator().signum() < 0 || (value != null && value < 0)) {
        return LeftOut.NEGATIVE;
      }
      if (item().priceOn() == null) {
        return LeftOut.NO_PRICE;
      }
      return value == null ? LeftOut.VALUE_UNKNOWN : null;
    }

    PortfolioSecurity entry(String base, Long total) {
      Long value = marketValue();
      Long cost = Holdings.sum(costs);
      boolean hasCost = cost != null && cost > 0 && quantity.numerator().signum() > 0;
      BigInteger costExact = hasCost ? BigInteger.valueOf(cost) : null;
      LeftOut leftOut = leftOut(base);
      return new PortfolioSecurity(
          item().securityUid(),
          item().securityName(),
          item().symbol(),
          item().currency(),
          quantity.rounded(),
          value,
          cost,
          hasCost ? Holdings.averageCostE10(cost, quantity, any.minorUnits()) : null,
          hasCost && value != null
              ? Holdings.ratioE6(BigInteger.valueOf(value).subtract(costExact), costExact)
              : null,
          share(value, total, leftOut),
          leftOut);
    }
  }

  /**
   * The cash of the accounts by currency, null where it does not fit in a long: the base currency
   * first, always there, then the others that are not zero. A cash account linked to several of the
   * accounts is counted once.
   */
  private static Map<String, Long> cash(String base, List<AccountHoldings> accounts) {
    Map<String, List<Long>> balances = new TreeMap<>();
    Set<String> seen = new HashSet<>();
    for (AccountHoldings a : accounts) {
      Holdings.add(balances, a.account().currency(), a.account().cashCents());
      for (LinkedCash l : a.account().linkedCash()) {
        if (seen.add(l.accountUid())) {
          Holdings.add(balances, l.currency(), l.balanceCents());
        }
      }
    }
    Map<String, Long> out = new LinkedHashMap<>();
    out.put(base, Holdings.sum(balances.getOrDefault(base, List.of())));
    balances.forEach(
        (currency, parts) -> {
          Long sum = Holdings.sum(parts);
          if (!currency.equals(base) && (sum == null || sum != 0)) {
            out.put(currency, sum);
          }
        });
    return out;
  }

  private static LeftOut cashLeftOut(String base, String currency, Long balance) {
    if (!currency.equals(base)) {
      return LeftOut.OTHER_CURRENCY;
    }
    if (balance == null) {
      return LeftOut.VALUE_UNKNOWN;
    }
    return balance < 0 ? LeftOut.NEGATIVE : null;
  }

  private static Long share(Long value, Long total, LeftOut leftOut) {
    return leftOut != null || total == null || total == 0
        ? null
        : Holdings.ratioE6(BigInteger.valueOf(value), BigInteger.valueOf(total));
  }

  private static PortfolioValueOnly valueOnly(String base, List<AccountHoldings> open) {
    List<Long> values = new ArrayList<>();
    for (AccountHoldings a : open) {
      if (a.account().valueOnly()) {
        values.add(a.account().currency().equals(base) ? a.account().valueCents() : null);
      }
    }
    return new PortfolioValueOnly(values.size(), Holdings.sum(values));
  }
}
