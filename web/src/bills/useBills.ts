import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { components } from '../api/schema'
import type { Forecast } from './forecast'

export type Bill = components['schemas']['Bill']

/** Each active schedule's next occurrence, or every occurrence due by `until` when given. */
export function useBills(until?: string) {
  return useQuery({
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

/** One account's projected daily balance from today to `until`: its line of a forecast of it alone. */
export function useForecast(accountUid: string | null, until: string) {
  return useQuery({
    queryKey: ['forecast', accountUid, until],
    enabled: accountUid !== null,
    queryFn: async ({ signal }): Promise<Forecast> => {
      const { data, error } = await api.GET('/api/forecast', {
        params: { query: { account: accountUid ? [accountUid] : [], until } },
        signal,
      })
      const line = data?.accounts?.[0]
      if (error || !line) throw apiError(error)
      return line
    },
  })
}

/** Enters or skips the schedule's next occurrence, then reads bills, forecasts and balances afresh. */
export function useAdvanceBill(action: 'enter' | 'skip') {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async (bill: Bill) => {
      const params = { path: { uid: bill.scheduleUid ?? '' } }
      const body = { occurrenceOn: bill.occurrenceOn ?? '' }
      const { data, error } =
        action === 'enter'
          ? await api.POST('/api/bills/{uid}/enter', { params, body })
          : await api.POST('/api/bills/{uid}/skip', { params, body })
      if (error || !data) throw apiError(error)
      return data
    },
    // A refused request (the occurrence moved on elsewhere) is also worth a fresh read.
    onSettled: () => {
      void client.invalidateQueries({ queryKey: ['bills'] })
      void client.invalidateQueries({ queryKey: ['forecast'] })
      void client.invalidateQueries({ queryKey: ['accounts'] })
      void client.invalidateQueries({ queryKey: ['account'] })
      void client.invalidateQueries({ queryKey: ['register'] })
    },
  })
}
