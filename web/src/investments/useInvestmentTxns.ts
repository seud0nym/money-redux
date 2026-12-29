import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { ApiError, apiError } from '../api/errors'
import type { components } from '../api/schema'
import { isCurrencyChanged, isUidInUse, useRefresh } from '../register/useEntry'
import type { Deletion } from '../register/useEntry'
import { PAGE_SIZE } from '../register/useRegister'
import type { PageSource } from '../register/useRegister'
import type { InvestmentSave, InvestmentTxnDetail } from './entryDraft'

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

/** One investment transaction as recorded, for editing. Read afresh each time an editor opens. */
export function useInvestmentTxn(uid: string) {
  return useQuery({
    queryKey: ['investment-transaction', uid],
    queryFn: async ({ signal }): Promise<InvestmentTxnDetail> => {
      const { data, error } = await api.GET('/api/investment-transactions/{uid}', {
        params: { path: { uid } },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data
    },
    gcTime: 0,
    staleTime: 0,
    retry: false,
  })
}

/**
 * Reads afresh what an investment transaction changes: the lists, the holdings and every balance,
 * its cash being in another account. Given a transaction, also forgets its cached read, so an
 * editor opened on it next waits for a fresh one.
 */
export function useRefreshInvestments(): (txnUid?: string) => void {
  const client = useQueryClient()
  const refresh = useRefresh()
  return (txnUid) => {
    if (txnUid) client.removeQueries({ queryKey: ['investment-transaction', txnUid] })
    refresh()
    for (const key of [INVESTMENT_TXNS.key, 'investments', 'portfolio', 'securities']) {
      void client.invalidateQueries({ queryKey: [key] })
    }
  }
}

/**
 * Creates or replaces an investment transaction, with its cash. As for an ordinary one, a new one
 * carries the uid its draft was made with, so sending it again after a lost answer makes no other.
 */
export function useSaveInvestmentTxn(accountUid: string) {
  const refresh = useRefreshInvestments()
  return useMutation({
    mutationFn: async ({ uid, version, confirmReconciled, input }: InvestmentSave) => {
      if (uid) {
        if (version === undefined) throw new ApiError('UNKNOWN')
        const { data, error } = await api.PUT('/api/investment-transactions/{uid}', {
          params: { path: { uid }, query: { version, confirmReconciled } },
          body: input,
        })
        if (error || !data) throw apiError(error)
        return data
      }
      const { data, error } = await api.POST('/api/accounts/{uid}/investment-transactions', {
        params: { path: { uid: accountUid } },
        body: input,
      })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: () => refresh(),
    onError: (err) => {
      // The page still shows the currency refused, or not yet what an earlier save made after all.
      const outdated = err instanceof ApiError && err.code === 'SECURITY_CURRENCY_CHANGED'
      if (outdated || isCurrencyChanged(err) || isUidInUse(err)) refresh()
    },
  })
}

/** Deletes an investment transaction and its cash. */
export function useDeleteInvestmentTxn() {
  const refresh = useRefreshInvestments()
  return useMutation({
    mutationFn: async ({ uid, version, confirmReconciled }: Deletion) => {
      const { error, response } = await api.DELETE('/api/investment-transactions/{uid}', {
        params: { path: { uid }, query: { version, confirmReconciled } },
      })
      if (error || !response.ok) throw apiError(error)
    },
    onSuccess: () => refresh(),
  })
}
