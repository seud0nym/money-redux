import { useQuery } from '@tanstack/react-query'
import { api } from '../api/client'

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

export function useAccount(uid: string) {
  return useQuery({
    queryKey: ['account', uid],
    queryFn: async () => {
      const { data, error } = await api.GET('/api/accounts/{uid}', { params: { path: { uid } } })
      if (error || !data) throw new Error('account')
      return data
    },
  })
}
