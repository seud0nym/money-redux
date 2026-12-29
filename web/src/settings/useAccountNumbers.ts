import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'

export const ACCOUNT_NUMBERS_KEY = ['account-numbers']

/** Whether the book keeps whole account numbers, and how many accounts have one. */
export function useAccountNumbers() {
  return useQuery({
    // Read again whenever Settings opens: an import changes it.
    gcTime: 0,
    queryKey: ACCOUNT_NUMBERS_KEY,
    queryFn: async () => {
      const { data, error } = await api.GET('/api/book/account-numbers')
      if (error || !data) throw apiError(error)
      return data
    },
  })
}

/** Turns keeping whole account numbers on, or off, which removes those the book has. */
export function useKeepAccountNumbers() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async (keepFull: boolean) => {
      const { data, error } = await api.PUT('/api/book/account-numbers', { body: { keepFull } })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: (data) => {
      client.setQueryData(ACCOUNT_NUMBERS_KEY, data)
      void client.invalidateQueries({ queryKey: ['account'] })
    },
  })
}
