package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** Body of {@code GET /api/investments}: every investment account, closed ones included. */
public record InvestmentList(List<InvestmentAccount> accounts) {}
