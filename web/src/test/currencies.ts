import type { QueryClient } from '@tanstack/react-query'
import { CURRENCIES_KEY } from '../api/useCurrencies'
import { minorUnitsLookup } from '../lib/currency'

/**
 * A synthetic `GET /api/currencies` body for tests: the book's minor units. AFN, IQD and BEF are
 * here because their ISO 4217 minor units differ from the digits `Intl` reports (issue 210).
 */
export const TEST_CURRENCIES = {
  currencies: [
    { code: 'AFN', minorUnits: 2, historic: false, enabled: true },
    { code: 'AUD', minorUnits: 2, historic: false, enabled: true },
    { code: 'BEF', minorUnits: 0, historic: true, enabled: false },
    { code: 'EUR', minorUnits: 2, historic: false, enabled: true },
    { code: 'GBP', minorUnits: 2, historic: false, enabled: true },
    { code: 'IQD', minorUnits: 3, historic: false, enabled: true },
    { code: 'JPY', minorUnits: 0, historic: false, enabled: true },
    { code: 'USD', minorUnits: 2, historic: false, enabled: true },
  ],
}

export const TEST_MINOR_UNITS = minorUnitsLookup(TEST_CURRENCIES.currencies)

/** Puts the currencies in a test's query cache, as if read once from the server. */
export function seedCurrencies(client: QueryClient) {
  client.setQueryData(CURRENCIES_KEY, TEST_CURRENCIES)
}
