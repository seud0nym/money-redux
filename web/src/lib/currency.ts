/**
 * A currency's minor units: the decimal places of every integer amount in it, as the book holds
 * them (`currency.minor_units`, read from `GET /api/currencies`). This is the scale for showing and
 * reading amounts, never the digits `Intl` reports for the currency, which differ for some (AFN,
 * IQD, BEF) and between browsers (docs/architecture.md, "Money scale").
 */
export type MinorUnits = (currency: string) => number

/** A currency the book does not have: its scale is unknown, so no amount in it can be shown. */
export class UnknownCurrencyError extends Error {
  constructor() {
    super('currency')
    this.name = 'UnknownCurrencyError'
  }
}

/** The lookup for a list of the book's currencies. Throws for a code not in the list. */
export function minorUnitsLookup(
  currencies: readonly { code?: string; minorUnits: number }[],
): MinorUnits {
  const byCode = new Map<string, number>()
  for (const c of currencies) {
    if (c.code) byCode.set(c.code, c.minorUnits)
  }
  return (currency) => {
    const digits = byCode.get(currency)
    if (digits === undefined) throw new UnknownCurrencyError()
    return digits
  }
}
