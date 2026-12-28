import { useQuery } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { components } from '../api/schema'
import { PAGE_SIZE } from '../register/useRegister'
import type { PageSource } from '../register/useRegister'

export type InvestmentTxn = components['schemas']['InvestmentTxnRow']

/** An investment account's activities, paged as its register is. They cannot be searched by text. */
export const INVESTMENT_TXNS: PageSource<InvestmentTxn> = {
  key: 'investment-transactions',
  get: async (uid, { from, to, cursor, direction }, signal) => {
    const { data, error } = await api.GET('/api/accounts/{uid}/investment-transactions', {
      params: { path: { uid }, query: { from, to, cursor, direction, limit: PAGE_SIZE } },
      signal,
    })
    if (error || !data) throw apiError(error)
    return data
  },
}

/**
 * Whether an investment account's own ledger holds anything besides its investment transactions,
 * such as cash from before it had a linked cash account.
 */
export function useOwnEntries(uid: string, enabled: boolean) {
  return useQuery({
    // Under the register's key: what changes a register can change this.
    queryKey: ['register', 'own-entries', uid],
    enabled,
    queryFn: async ({ signal }) => {
      const request = { params: { path: { uid }, query: { limit: 1 } }, signal }
      const [all, activities] = await Promise.all([
        api.GET('/api/accounts/{uid}/register', request),
        api.GET('/api/accounts/{uid}/investment-transactions', request),
      ])
      if (all.error || !all.data) throw apiError(all.error)
      if (activities.error || !activities.data) throw apiError(activities.error)
      return all.data.totalRows > activities.data.totalRows
    },
  })
}
