import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { AccountDetail, AccountInput } from './accountDraft'

export function useAccounts() {
  return useQuery({
    queryKey: ['accounts'],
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
