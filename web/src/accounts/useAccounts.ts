import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import { inputFromAccount } from './accountDraft'
import type { AccountDetail, AccountInput } from './accountDraft'

export function useAccounts() {
  return useQuery({
    queryKey: ['accounts'],
    // The balances are as at today: a window come back to on another day reads them again.
    refetchOnWindowFocus: 'always',
    queryFn: async () => {
      const { data, error } = await api.GET('/api/accounts')
      if (error || !data) throw new Error('accounts')
      return data
    },
  })
}

export function useAccount(uid: string, options: { enabled?: boolean } = {}) {
  return useQuery({
    enabled: options.enabled,
    gcTime: 0,
    queryKey: ['account', uid],
    queryFn: async () => {
      const { data, error } = await api.GET('/api/accounts/{uid}', { params: { path: { uid } } })
      if (error || !data) throw new Error('account')
      return data
    },
  })
}

/** What a save sends: a new account, or a replacement at the version read. */
export interface SaveAccount {
  uid?: string
  version?: number
  input: AccountInput
}

/** Creates an account, or replaces one (closing is `closedOn` set, reopening is it cleared). */
export function useSaveAccount() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({ uid, version, input }: SaveAccount): Promise<AccountDetail> => {
      if (uid && version === undefined) throw apiError(undefined)
      const { data, error } = uid
        ? await api.PUT('/api/accounts/{uid}', {
            params: { path: { uid }, query: { version: version as number } },
            body: input,
          })
        : await api.POST('/api/accounts', { body: input })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: ['accounts'] })
      void client.invalidateQueries({ queryKey: ['account'] })
      void client.invalidateQueries({ queryKey: ['register'] })
    },
  })
}

/**
 * A save replaces the whole account, so this reads it, changes only `favourite` and sends it back at
 * the version read: a change made elsewhere in between is refused (`STALE`), not overwritten.
 */
export function useSetFavourite() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({ uid, favourite }: { uid: string; favourite: boolean }) => {
      const read = await api.GET('/api/accounts/{uid}', { params: { path: { uid } } })
      if (read.error || !read.data) throw apiError(read.error)
      const { error, data } = await api.PUT('/api/accounts/{uid}', {
        params: { path: { uid }, query: { version: read.data.version } },
        body: { ...inputFromAccount(read.data), favourite },
      })
      if (error || !data) throw apiError(error)
      return data
    },
    // Pending until the list is read again, so the star cannot be pressed on an old state.
    onSettled: () =>
      Promise.all([
        client.invalidateQueries({ queryKey: ['accounts'] }),
        client.invalidateQueries({ queryKey: ['account'] }),
      ]),
  })
}
