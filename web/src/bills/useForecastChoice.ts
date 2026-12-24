import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { api } from '../api/client'
import { apiError } from '../api/errors'

const KEY = ['forecast-choice']

/** The accounts the forecast is for, kept in the user's settings on the server. */
export interface ForecastChoice {
  /**
   * The accounts picked, or null for the default set (every open account in forecasts). One that
   * has closed since is still listed.
   */
  uids: string[] | null
  /** True until the kept choice is read: no forecast is asked for before that. */
  pending: boolean
  /** The kept choice could not be read, so `uids` is the one read last, or the default set. */
  readFailed: boolean
  /** The last pick could not be kept; it applies until the page is left. */
  saveFailed: boolean
  /** Picks the accounts and keeps them. None is kept as the default set. */
  pick: (uids: string[]) => void
}

/**
 * The user's forecast choice. What is picked here applies at once and until the page is left,
 * whatever the server answers, so that a slow or refused save never moves the picker.
 */
export function useForecastChoice(): ForecastChoice {
  const client = useQueryClient()
  const [picked, setPicked] = useState<string[] | null>(null)
  const kept = useQuery({
    queryKey: KEY,
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/settings', { signal })
      if (error || !data) throw apiError(error)
      return data.forecastAccountUids ?? []
    },
  })
  const save = useMutation({
    // One at a time, in the order picked, so that the last pick is the one kept.
    scope: { id: 'forecast-choice' },
    mutationFn: async (forecastAccountUids: string[]) => {
      // Only this part of the settings is sent; the server leaves the rest as it is.
      const { data, error } = await api.PUT('/api/settings', { body: { forecastAccountUids } })
      if (error || !data) throw apiError(error)
      return data.forecastAccountUids ?? []
    },
    // The read this pick was made over. Closing the book drops it, and a later one is another.
    onMutate: () => client.getQueryCache().find({ queryKey: KEY }),
    onSuccess: async (uids, _picked, read) => {
      // The book was closed since: what is held now, if anything, is read from another opening.
      if (!read || client.getQueryCache().find({ queryKey: KEY }) !== read) return
      // An older read still under way must not land after, and undo, this save.
      await client.cancelQueries({ queryKey: KEY })
      client.setQueryData(KEY, uids)
    },
  })
  return {
    uids: picked ?? (kept.data?.length ? kept.data : null),
    pending: picked === null && kept.isPending,
    readFailed: picked === null && kept.isError,
    saveFailed: save.isError,
    pick: (uids) => {
      setPicked(uids)
      save.mutate(uids)
    },
  }
}
