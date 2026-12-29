import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { components } from '../api/schema'

type ApiSecurity = components['schemas']['SecurityDetail']
export type SecurityInput = components['schemas']['SecurityInput']

/** The securities' kinds, as the server accepts them. */
export const SECURITY_KINDS = [
  'share',
  'etf',
  'managed_fund',
  'term_deposit',
  'bond',
  'option',
  'index',
  'cash',
  'super',
  'crypto',
  'other',
] as const

/** The generated types leave every text field optional; the server always sends these, so they are made plain. */
export type Security = Omit<ApiSecurity, 'uid' | 'name' | 'kind' | 'currencyCode'> & {
  uid: string
  name: string
  kind: string
  currencyCode: string
}

function plain(s: ApiSecurity): Security {
  return {
    ...s,
    uid: s.uid ?? '',
    name: s.name ?? '',
    kind: s.kind ?? 'other',
    currencyCode: s.currencyCode ?? '',
  }
}

/** Every security, hidden and closed included, by name. */
export function useSecurities() {
  return useQuery({
    queryKey: ['securities'],
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/securities', { signal })
      if (error || !data) throw apiError(error)
      return (data.securities ?? []).map(plain)
    },
  })
}

function useRefresh() {
  const client = useQueryClient()
  return () => {
    void client.invalidateQueries({ queryKey: ['securities'] })
    void client.invalidateQueries({ queryKey: ['investments'] })
    void client.invalidateQueries({ queryKey: ['portfolio'] })
  }
}

/** Makes a security, or replaces one's fields when `uid` and the `version` read are given. */
export function useSaveSecurity() {
  const refresh = useRefresh()
  return useMutation({
    mutationFn: async (input: { uid?: string; version?: number; body: SecurityInput }) => {
      if (input.uid === undefined) {
        const { data, error } = await api.POST('/api/securities', { body: input.body })
        if (error || !data) throw apiError(error)
        return plain(data)
      }
      const { data, error } = await api.PUT('/api/securities/{uid}', {
        params: { path: { uid: input.uid }, query: { version: input.version ?? 0 } },
        body: input.body,
      })
      if (error || !data) throw apiError(error)
      return plain(data)
    },
    onSuccess: refresh,
    // A refused save (a stale version above all) reads the list again, so reopening starts from the current row.
    onError: refresh,
  })
}

/** Deletes a security that has no history. */
export function useDeleteSecurity() {
  const refresh = useRefresh()
  return useMutation({
    mutationFn: async (input: { uid: string; version: number }) => {
      const { error } = await api.DELETE('/api/securities/{uid}', {
        params: { path: { uid: input.uid }, query: { version: input.version } },
      })
      if (error) throw apiError(error)
    },
    onSuccess: refresh,
    // A refused save (a stale version above all) reads the list again, so reopening starts from the current row.
    onError: refresh,
  })
}
