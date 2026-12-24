import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { components } from '../api/schema'
import { FORMAT_SETTINGS_KEY } from './FormatSettings'

export type UserSettings = components['schemas']['UserSettings']
export type UserSettingsInput = components['schemas']['UserSettingsInput']

const KEY = ['settings']

/** The current user's locale, financial-year start and first day of the week. */
export function useSettings() {
  return useQuery({
    queryKey: KEY,
    retry: false,
    // Read afresh on each visit, and not again while the form is open: the form starts from this
    // read, and a late refresh would leave it showing (and saving) older values.
    gcTime: 0,
    staleTime: Infinity,
    queryFn: async () => {
      const { data, error } = await api.GET('/api/settings')
      if (error || !data) throw apiError(error)
      return data
    },
  })
}

/** Makes the whole page format with these settings, as the server now has them. */
export function useFollowSettings() {
  const client = useQueryClient()
  return async (data: UserSettings) => {
    // An older formatting read still under way must not land after, and undo, this.
    await client.cancelQueries({ queryKey: FORMAT_SETTINGS_KEY })
    // (A failed first read holds an entry without data, which this must still fill.)
    if (client.getQueryState(FORMAT_SETTINGS_KEY)) client.setQueryData(FORMAT_SETTINGS_KEY, data)
  }
}

/** Saves the four settings of the form, leaving the forecast choice as it is; the server's answer replaces the cached ones. */
export function useSaveSettings() {
  const client = useQueryClient()
  const follow = useFollowSettings()
  return useMutation({
    mutationFn: async (body: UserSettingsInput) => {
      const { data, error } = await api.PUT('/api/settings', { body })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: async (data) => {
      // Only update a read that is still held: recreating a collected one would, with the read
      // never repeated, hide a later change made elsewhere.
      if (client.getQueryData(KEY)) client.setQueryData(KEY, data)
      // The whole page's formatting follows the saved settings.
      await follow(data)
    },
  })
}
