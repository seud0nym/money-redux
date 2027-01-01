import { useQuery } from '@tanstack/react-query'
import { api } from './client'

export function useHealth() {
  return useQuery({
    // Poll, so the badge follows the server going down or coming back.
    refetchInterval: 30_000,
    queryKey: ['health'],
    queryFn: async () => {
      // Not /api/health, which a server answers to anyone: this one also says, by a 401, that the
      // session (standalone: the token) is over, and asking does not keep a session alive.
      const { response } = await api.GET('/api/session')
      if (!response.ok) throw new Error('health')
      return true
    },
  })
}
