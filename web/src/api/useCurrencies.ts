import { useQuery } from '@tanstack/react-query'
import { minorUnitsLookup, type MinorUnits } from '../lib/currency'
import { api } from './client'
import type { components } from './schema'

export const CURRENCIES_KEY = ['currencies']

type CurrencyList = components['schemas']['CurrencyList']

// Module level, so React Query keeps the lookup until the list changes.
const toLookup = (data: CurrencyList): MinorUnits => minorUnitsLookup(data.currencies ?? [])

/**
 * The book's minor units per currency, the scale of every amount the API sends and takes. Read
 * once: a currency's minor units do not change while the book is open.
 */
export function useMinorUnits() {
  return useQuery({
    queryKey: CURRENCIES_KEY,
    staleTime: Infinity,
    queryFn: async () => {
      const { data, error } = await api.GET('/api/currencies')
      if (error || !data) throw new Error('currencies')
      return data
    },
    select: toLookup,
  })
}
