import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useState } from 'react'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { HomePanel } from './panelChoice'

const KEY = ['home-panels']

/** The Home page's panels, kept in the user's settings on the server. */
export interface PanelChoice {
  /** The kept arrangement, or the one made on this visit; empty for the default. */
  panels: HomePanel[]
  /** True until the kept arrangement is read: no panel is shown before that. */
  pending: boolean
  /** It could not be read, so a change is not saved: it would write over what is kept. */
  readFailed: boolean
  /** The last change could not be kept; it applies until the page is left. */
  saveFailed: boolean
  set: (panels: HomePanel[]) => void
}

/**
 * The user's arrangement. A change applies at once and until the page is left, whatever the server
 * answers, so that a slow or refused save never moves a panel back.
 */
export function usePanelChoice(): PanelChoice {
  const client = useQueryClient()
  const [changed, setChanged] = useState<HomePanel[] | null>(null)
  const kept = useQuery({
    queryKey: KEY,
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/settings', { signal })
      if (error || !data) throw apiError(error)
      return data.homePanels ?? []
    },
  })
  const save = useMutation({
    // One at a time, in the order made, so that the last change is the one kept.
    scope: { id: 'home-panels' },
    mutationFn: async (homePanels: HomePanel[]) => {
      // Only this part of the settings is sent; the server leaves the rest as it is.
      const { data, error } = await api.PUT('/api/settings', { body: { homePanels } })
      if (error || !data) throw apiError(error)
      return data.homePanels ?? []
    },
    // The read this change was made over. Closing the book drops it, and a later one is another.
    onMutate: () => client.getQueryCache().find({ queryKey: KEY }),
    onSuccess: async (panels, _changed, read) => {
      if (!read || client.getQueryCache().find({ queryKey: KEY }) !== read) return
      // An older read still under way must not land after, and undo, this save.
      await client.cancelQueries({ queryKey: KEY })
      client.setQueryData(KEY, panels)
    },
  })
  const readFailed = kept.isError && kept.data === undefined
  return {
    panels: changed ?? kept.data ?? [],
    pending: changed === null && kept.isPending,
    readFailed,
    saveFailed: save.isError,
    set: (panels) => {
      setChanged(panels)
      if (!readFailed) save.mutate(panels)
    },
  }
}
