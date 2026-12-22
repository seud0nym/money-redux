import { useQuery } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'

/** Spending by top-level category over the server's default period: the last 30 days. */
export function useSpending() {
  return useQuery({
    queryKey: ['spending'],
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/spending', { signal })
      if (error || !data) throw apiError(error)
      return data
    },
  })
}
