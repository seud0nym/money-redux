import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect } from 'react'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { components } from '../api/schema'

export type ImportInfo = components['schemas']['ImportInfo']
export type ImportStatus = components['schemas']['ImportStatus']

const KEY = ['import']

/** How many import messages the WebSocket has delivered; lets an upload see if one arrived during it. */
let socketMessages = 0

/** How long to wait before the app's WebSocket is opened again after it closes. */
const RECONNECT_MS = 3000

/** The header the upload must carry: a custom header keeps another site's page from posting here. */
const REQUEST_HEADER = 'X-MoneyRedux-Request'

/** The marker account and the import's state. Fed by {@link useImportEvents}; polls while a run is going. */
export function useImportInfo() {
  const query = useQuery({
    queryKey: KEY,
    // The socket is the main route; this covers a missed message or a dropped socket.
    refetchInterval: (q) => (q.state.data?.status?.state === 'RUNNING' ? 2000 : false),
    queryFn: async () => {
      const { data, error } = await api.GET('/api/import')
      if (error || !data) throw new Error('import')
      return data
    },
  })

  return query
}

export interface ImportRequest {
  file: File
  password: string
  confirmOwnFile: boolean
  confirmOlder: boolean
}

/** Uploads the Money file. Resolves with the first status (running); later ones arrive as messages. */
export function useStartImport() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({ file, password, confirmOwnFile, confirmOlder }: ImportRequest) => {
      const form = new FormData()
      // When Money saved the file: the server's copy would otherwise carry the upload's time.
      form.append('lastModified', String(file.lastModified))
      if (password) form.append('password', password)
      if (confirmOwnFile) form.append('confirmOwnFile', 'true')
      if (confirmOlder) form.append('confirmOlder', 'true')
      // The file goes last: the server reads the other parts first.
      form.append('file', file)
      const response = await fetch('/api/import', {
        method: 'POST',
        headers: { [REQUEST_HEADER]: 'web' },
        body: form,
      })
      const body: unknown = await response.json().catch(() => null)
      if (!response.ok) throw apiError(body)
      return body as ImportStatus
    },
    // The status carries no run id, so note how many import messages the socket has delivered.
    onMutate: () => ({ messages: socketMessages }),
    onSuccess: (status, _request, context) => {
      // A message that arrived since the upload started describes this run and is newer than this
      // response, which may be a run that has already finished: keep it. A refetch is not counted:
      // one that started mid-upload can still describe the previous run (the poll corrects a stale
      // RUNNING).
      if (socketMessages !== context?.messages) return
      client.setQueryData<ImportInfo>(KEY, (old) => (old ? { ...old, status } : old))
    },
  })
}

/**
 * Listens on the server's WebSocket for the import's progress, for the whole app: the import screen
 * shows it, and when a run finishes every query is refetched, so other open screens (accounts,
 * registers) show the new data.
 */
export function useImportEvents() {
  const client = useQueryClient()
  useEffect(() => {
    if (typeof WebSocket === 'undefined') return
    const scheme = window.location.protocol === 'https:' ? 'wss' : 'ws'
    let socket: WebSocket | undefined
    let retry: ReturnType<typeof setTimeout> | undefined
    let stopped = false
    let wasConnected = false

    const connect = () => {
      try {
        socket = new WebSocket(`${scheme}://${window.location.host}/api/ws`)
      } catch {
        return
      }
      socket.onopen = () => {
        // Messages sent while the socket was down are not replayed: refetch instead.
        if (wasConnected) void client.invalidateQueries()
        wasConnected = true
      }
      socket.onmessage = (event) => {
        let message: { type?: string; status?: ImportStatus }
        try {
          message = JSON.parse(String(event.data))
        } catch {
          return
        }
        if (message.type !== 'import' || !message.status) return
        const status = message.status
        socketMessages++
        client.setQueryData<ImportInfo>(KEY, (old) => (old ? { ...old, status } : old))
        if (status.state === 'DONE') void client.invalidateQueries()
      }
      socket.onclose = () => {
        if (!stopped) retry = setTimeout(connect, RECONNECT_MS)
      }
    }
    connect()
    return () => {
      stopped = true
      clearTimeout(retry)
      socket?.close()
    }
  }, [client])
}
