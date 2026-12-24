package io.github.seud0nym.moneyredux.server;

/** Where a holding's cost basis and realised gain come from. */
public enum CostMethod {
  /** The tax lots: they account for the units held. */
  LOTS,
  /** The average cost of its activities: it has no lots, or they do not match the units held. */
  AVERAGE
}
