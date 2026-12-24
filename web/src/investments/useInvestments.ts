import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { ApiError, apiError } from '../api/errors'
import type { components } from '../api/schema'
import { isCurrencyChanged } from '../register/useEntry'

type ApiAccount = components['schemas']['InvestmentAccount']
type ApiHolding = components['schemas']['HoldingItem']
type ApiLinkedCash = components['schemas']['LinkedCash']

/** The generated types leave every text field optional; the server always sends them, so they are made plain here. */
export type Holding = Omit<ApiHolding, 'securityUid' | 'securityName' | 'currency'> & {
  securityUid: string
  securityName: string
  currency: string
}
export type LinkedCash = Omit<ApiLinkedCash, 'accountUid' | 'name' | 'currency'> & {
  accountUid: string
  name: string
  currency: string
}
export type InvestmentAccount = Omit<
  ApiAccount,
  'uid' | 'name' | 'currency' | 'holdings' | 'linkedCash'
> & {
  uid: string
  name: string
  currency: string
  holdings: Holding[]
  linkedCash: LinkedCash[]
}

function plain(a: ApiAccount): InvestmentAccount {
  return {
    ...a,
    uid: a.uid ?? '',
    name: a.name ?? '',
    currency: a.currency ?? '',
    holdings: (a.holdings ?? []).map((h) => ({
      ...h,
      securityUid: h.securityUid ?? '',
      securityName: h.securityName ?? '',
      currency: h.currency ?? '',
    })),
    linkedCash: (a.linkedCash ?? []).map((l) => ({
      ...l,
      accountUid: l.accountUid ?? '',
      name: l.name ?? '',
      currency: l.currency ?? '',
    })),
  }
}

/** Every investment account with its holdings, cost, gains and value. */
export function useInvestments() {
  return useQuery({
    queryKey: ['investments'],
    // As at today, like the account list: read again on return to the window.
    refetchOnWindowFocus: 'always',
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/investments', { signal })
      if (error || !data) throw apiError(error)
      return (data.accounts ?? []).map(plain)
    },
  })
}

function useRefresh() {
  const client = useQueryClient()
  return () => {
    void client.invalidateQueries({ queryKey: ['investments'] })
    void client.invalidateQueries({ queryKey: ['portfolio'] })
    void client.invalidateQueries({ queryKey: ['accounts'] })
    void client.invalidateQueries({ queryKey: ['account'] })
    void client.invalidateQueries({ queryKey: ['register'] })
  }
}

/** Enters a security's price (x 10^10) for a day, then reads the page afresh. */
export function usePutPrice() {
  const refresh = useRefresh()
  return useMutation({
    mutationFn: async (input: {
      securityUid: string
      asOf: string
      priceE10: number
      currencyCode: string
    }) => {
      const { data, error } = await api.POST('/api/securities/{uid}/prices', {
        params: { path: { uid: input.securityUid } },
        body: { asOf: input.asOf, priceE10: input.priceE10, currencyCode: input.currencyCode },
      })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: refresh,
    // The page still shows the currency the price was refused in.
    onError: (error) => {
      if (error instanceof ApiError && error.code === 'SECURITY_CURRENCY_CHANGED') refresh()
    },
  })
}

/**
 * Records a value-only account's value on a day, then reads the page afresh. The `uid` is made by the caller,
 * one per attempt, so that sending the same request again after a lost answer makes no second valuation.
 */
export function useCreateValuation() {
  const refresh = useRefresh()
  return useMutation({
    mutationFn: async (input: {
      accountUid: string
      uid: string
      postedOn: string
      valueCents: number
      currencyCode: string
    }) => {
      const { data, error } = await api.POST('/api/accounts/{uid}/valuations', {
        params: { path: { uid: input.accountUid } },
        body: {
          uid: input.uid,
          postedOn: input.postedOn,
          valueCents: input.valueCents,
          currencyCode: input.currencyCode,
        },
      })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: refresh,
    // The page still shows the currency the value was refused in.
    onError: (error) => {
      if (isCurrencyChanged(error)) refresh()
    },
  })
}
