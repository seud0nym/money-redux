import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import type { QueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { components } from '../api/schema'
import type { ForecastSet } from './forecast'

export type Bill = components['schemas']['Bill']

/** Each active schedule's next occurrence, or every occurrence due by `until` when given. */
export function useBills(until?: string, enabled = true) {
  return useQuery({
    enabled,
    queryKey: ['bills', until ?? null],
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/bills', {
        params: { query: until ? { until } : {} },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data.bills ?? []
    },
  })
}

/**
 * The projected daily balance of the accounts in `accountUids` from today to `until`, each on its
 * own line, and their total. `null` asks for the default set: every open account included in
 * forecasts. An empty list asks for nothing, so no request is made.
 */
export function useForecast(accountUids: string[] | null, until: string, enabled = true) {
  return useQuery({
    queryKey: ['forecast', accountUids ?? null, until],
    // Keep the last forecast while the next loads, so the chart stays mounted and keeps its legend.
    placeholderData: keepPreviousData,
    enabled: enabled && (accountUids === null || accountUids.length > 0),
    queryFn: async ({ signal }): Promise<ForecastSet> => {
      const { data, error } = await api.GET('/api/forecast', {
        params: { query: { account: accountUids ?? [], until } },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data
    },
  })
}

/** Reads afresh what entering or skipping a bill changes. */
export function refreshAfterBill(client: QueryClient) {
  void client.invalidateQueries({ queryKey: ['bills'] })
  void client.invalidateQueries({ queryKey: ['forecast'] })
  void client.invalidateQueries({ queryKey: ['accounts'] })
  void client.invalidateQueries({ queryKey: ['account'] })
  void client.invalidateQueries({ queryKey: ['register'] })
  // One entered while its account is being reconciled can be on the statement.
  void client.invalidateQueries({ queryKey: ['statement'] })
  void client.invalidateQueries({ queryKey: ['statements'] })
}

/** Enters or skips the schedule's next occurrence, then reads bills, forecasts and balances afresh. */
export function useAdvanceBill(action: 'enter' | 'skip') {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async (bill: Bill) => {
      const params = { path: { uid: bill.scheduleUid ?? '' } }
      // What the user reviewed: the server refuses a bill that has changed since.
      const body = { occurrenceOn: bill.occurrenceOn ?? '', version: bill.version }
      const { data, error } = await api.POST(`/api/bills/{uid}/${action}`, { params, body })
      if (error || !data) throw apiError(error)
      return data
    },
    // A refused request (the bill changed or moved on elsewhere) is also worth a fresh read.
    onSettled: () => refreshAfterBill(client),
  })
}
