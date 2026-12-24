import { useQuery } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'

/** The open investment accounts as one portfolio. Both investment panels read it from here. */
export function usePortfolio() {
  return useQuery({
    queryKey: ['portfolio'],
    // As at today, like the account list: read again on return to the window.
    refetchOnWindowFocus: 'always',
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/portfolio', { signal })
      if (error || !data) throw apiError(error)
      return data
    },
  })
}
