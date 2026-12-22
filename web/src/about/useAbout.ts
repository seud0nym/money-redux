import { useQuery } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { components } from '../api/schema'

export type About = components['schemas']['About']

/** The running server's build and runtime details, read afresh on each visit. */
export function useAbout() {
  return useQuery({
    queryKey: ['about'],
    queryFn: async () => {
      const { data, error } = await api.GET('/api/about')
      if (error || !data) throw apiError(error)
      return data
    },
  })
}
