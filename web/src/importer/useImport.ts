import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useEffect, useState } from 'react'
import { api } from '../api/client'
import { ApiError, apiError } from '../api/errors'
import type { components } from '../api/schema'
import {
  isUnauthorized,
  markBookLocked,
  markUnauthorizedLater,
  sessionHeaders,
  signedInAgainLater,
} from '../api/session'
import { BUILD_HEADER, webBuild } from '../api/webBuild'
import { bookHeaders, bookQuery, bookTurnedLater, noteShownBook, shownBook } from '../api/whichBook'
import { refreshAfterBill } from '../bills/useBills'
import { ACCOUNT_NUMBERS_KEY } from '../settings/useAccountNumbers'
import {
  applyBookStatus,
  BOOK_STATE_KEY,
  BOOKS_KEY,
  forgetUnreachableBook,
  type BookStatus,
  type Secret,
} from '../book/useBook'

export type ImportInfo = components['schemas']['ImportInfo']
export type ImportStatus = components['schemas']['ImportStatus']

const KEY = ['import']

/**
 * How many import and book-state messages the WebSocket has delivered; lets an upload see if one
 * arrived during it. A book state counts: a lock and unlock replace the import service, and an
 * upload answered after that describes a service that has gone.
 */
let socketMessages = 0

/** How many of those were book states. */
let bookMessages = 0

/**
 * Waits before the app's WebSocket is opened again after it closes: doubling from the first to the
 * last, then held there. The server's shutdown grace is 10 to 30 s (default 15 s) and a window that
 * is not back by then loses the server, so the first tries are quick and the wait never grows past 5 s.
 */
export const RECONNECT_MS = [1000, 2000, 4000, 5000]

/** How long the follow-up session request may take before the reconnect goes ahead without its answer. */
const PROBE_MS = 3000

/**
 * How long the window may hear nothing from the server before it stops showing the book, which could
 * have been locked meanwhile. A brief drop is over within the first tries.
 */
export const SOCKET_GRACE_MS = 10_000

/**
 * How long a socket may bring nothing before it is taken for dead and replaced: a browser can keep
 * one open long after its connection has gone. The server sends a message every 3 s
 * (`ServerApp.ALIVE_INTERVAL`). Shorter than {@link SOCKET_GRACE_MS}, so that a connection that only
 * stalled is replaced before the app is hidden.
 */
export const SOCKET_SILENCE_MS = 7_000

/** The wait before try number `attempt` (0 for the first retry after a drop). */
export function reconnectDelay(attempt: number) {
  return RECONNECT_MS[Math.min(attempt, RECONNECT_MS.length - 1)]
}

/** The header an upload must carry: a custom header keeps another site's page from posting here. */
export const REQUEST_HEADER = 'X-MoneyRedux-Request'

/** The marker account and the import's state. Fed by {@link useImportEvents}; polls while a run is going. */
export function useImportInfo() {
  const client = useQueryClient()
  const query = useQuery({
    queryKey: KEY,
    // The socket is the main route; this covers a missed message or a dropped socket.
    refetchInterval: (q) => (q.state.data?.status?.state === 'RUNNING' ? 2000 : false),
    queryFn: async () => {
      const before = client.getQueryData<ImportInfo>(KEY)?.status?.state
      const { data, error } = await api.GET('/api/import')
      if (error || !data) throw new Error('import')
      // A run this request saw finish, which the socket did not report: refetch everything else,
      // as the socket's DONE does. A first import fills the currencies, which are cached for good.
      if (before === 'RUNNING' && data.status?.state === 'DONE') {
        void client.invalidateQueries({ predicate: (q) => q.queryKey[0] !== KEY[0] })
      }
      return data
    },
  })

  return query
}

/**
 * How the book an import makes is protected, when there is no book yet (docs/schema-design.md
 * D18.10): with the Money file's password, another, or none, which the user has confirmed.
 */
export type Protection = { kind: 'same' } | { kind: 'other'; password: Secret } | { kind: 'none' }

export interface ImportRequest {
  file: File
  /** The Money file's password; empty for none. */
  password: Secret
  confirmOwnFile: boolean
  confirmOlder: boolean
  /** How many rows made here the re-import may remove, as the refused one told; null for none. */
  confirmRemovals: number | null
  /** Only for a new book (`newBook` in the import info): the book the import makes. */
  newBook?: { baseCurrency: string; name: string }
  /** Only when there is no book file (`chooseProtection` in the import info). */
  protection?: Protection
}

/**
 * Uploads the Money file. Resolves with the first status (running); later ones arrive as messages.
 *
 * @param onUploading called with true as the upload is sent and false once it is answered or fails,
 *   after `onStarted`: until then the run may already have made the book
 * @param onStarted called with the token that claims the new book's recovery key, or null when there
 *   is none to claim. It is given here only, never kept in the mutation or query cache.
 */
export function useStartImport({
  onUploading,
  onStarted,
}: {
  onUploading?: (uploading: boolean) => void
  onStarted?: (claimToken: string | null) => void
} = {}) {
  const client = useQueryClient()
  return useMutation({
    // The mutation carries passwords: it is forgotten as soon as nothing shows it, and never waits,
    // holding them, for a network the browser thinks is away.
    gcTime: 0,
    networkMode: 'always',
    mutationFn: async ({
      file,
      password,
      confirmOwnFile,
      confirmOlder,
      confirmRemovals,
      newBook,
      protection,
    }: ImportRequest) => {
      const form = new FormData()
      // When Money saved the file: the server's copy would otherwise carry the upload's time.
      form.append('lastModified', String(file.lastModified))
      const moneyPassword = password.take()
      if (moneyPassword) form.append('password', moneyPassword)
      if (confirmOwnFile) form.append('confirmOwnFile', 'true')
      if (confirmOlder) form.append('confirmOlder', 'true')
      if (confirmRemovals !== null) form.append('confirmRemovals', String(confirmRemovals))
      if (newBook) {
        form.append('baseCurrency', newBook.baseCurrency)
        form.append('bookName', newBook.name)
      }
      if (protection) {
        form.append('protection', protection.kind)
        if (protection.kind === 'other') form.append('bookPassword', protection.password.take())
        if (protection.kind === 'none') form.append('confirmNotEncrypted', 'true')
      }
      // The file goes last: the server reads the other parts first.
      form.append('file', file)
      onUploading?.(true)
      const refused = markUnauthorizedLater()
      const signedInAgain = signedInAgainLater()
      const bookTurned = bookTurnedLater()
      try {
        const response = await fetch('/api/import', {
          method: 'POST',
          headers: {
            [REQUEST_HEADER]: 'web',
            [BUILD_HEADER]: webBuild(),
            ...sessionHeaders(),
            ...bookHeaders(),
          },
          body: form,
        })
        // As the typed client does: the book was locked, so the gate asks for its state again.
        if (response.status === 423) markBookLocked()
        const body: unknown = await response.json().catch(() => null)
        if (!response.ok) {
          const failure = apiError(body)
          if (failure.code === 'UNAUTHORIZED') refused()
          throw failure
        }
        // As the typed client does: the run is not of the book, or the person, shown now.
        if (signedInAgain()) throw new ApiError('UNAUTHORIZED')
        if (bookTurned()) throw new ApiError('BOOK_CLOSED')
        const { claimToken, ...status } = body as components['schemas']['ImportStarted']
        onStarted?.(claimToken ?? null)
        return status as ImportStatus
      } finally {
        onUploading?.(false)
      }
    },
    // The status carries no run id, so note how many import messages the socket has delivered.
    onMutate: () => ({ messages: socketMessages, books: bookMessages }),
    onSuccess: (status, _request, context) => {
      // A message that arrived since the upload started may be newer than this response, so the
      // response is not applied. An import message describes this run (which may have finished):
      // keep it. A book state may mean the service the upload went to has gone, but says nothing of
      // the import (a first connection's snapshot, the run's own messages missed): fetch the status,
      // now that the server has taken the upload. A refetch is not counted: one that started
      // mid-upload can still describe the previous run (the poll corrects a stale RUNNING).
      if (socketMessages !== context?.messages) {
        if (bookMessages !== context?.books) void client.invalidateQueries({ queryKey: KEY })
        return
      }
      client.setQueryData<ImportInfo>(KEY, (old) => (old ? { ...old, status } : old))
    },
  })
}

/** The server's close code for a socket whose session has ended (`SignIn.SOCKET_SESSION_ENDED`). */
const SOCKET_SESSION_ENDED = 4401

/**
 * Holds the server's WebSocket open for the whole window, as the standalone server needs: it shuts
 * down when no window holds one. Reconnects with backoff after a drop or a silence, and stops on a 401
 * (a browser does not show a socket's handshake status, so a socket that never opened is followed by
 * a plain request to find out). A change to a security refetches the queries that show securities.
 * It also listens for the import's progress: the import screen shows it, and when a run finishes
 * every query is refetched, so other open screens (accounts, registers) show the new data.
 *
 * @returns whether the window has heard nothing for longer than {@link SOCKET_GRACE_MS}, and so does
 *   not know whether the book is still open; until the server sends its state again
 */
export function useImportEvents(): boolean {
  const client = useQueryClient()
  const [outOfReach, setOutOfReach] = useState(false)
  useEffect(() => {
    if (typeof WebSocket === 'undefined') return
    const scheme = window.location.protocol === 'https:' ? 'wss' : 'ws'
    let socket: WebSocket | undefined
    let retry: ReturnType<typeof setTimeout> | undefined
    let stopped = false
    const refused = markUnauthorizedLater()
    let wasConnected = false
    let attempt = 0
    let probe: AbortController | undefined
    let grace: ReturnType<typeof setTimeout> | undefined
    let silence: ReturnType<typeof setTimeout> | undefined

    /** Counts from the last message, over however many tries it takes to hear the next. */
    const startGrace = () => {
      clearTimeout(grace)
      grace = setTimeout(() => {
        setOutOfReach(true)
        forgetUnreachableBook(client)
      }, SOCKET_GRACE_MS)
    }

    const connect = () => {
      if (stopped || isUnauthorized()) return
      let opened = false
      let ended = false
      // Whether this socket has brought the book's state, which it should first: until then nothing
      // else it brings says that the book is still open. A window that shows the list of books has
      // none, and is told only that the server is there.
      let told = shownBook() === null
      let current: WebSocket
      try {
        current = socket = new WebSocket(`${scheme}://${window.location.host}/api/ws${bookQuery()}`)
      } catch {
        return
      }
      const startSilence = () => {
        clearTimeout(silence)
        silence = setTimeout(() => {
          // Its close may be reported only much later, or never: this one is done with now.
          current.close()
          end()
        }, SOCKET_SILENCE_MS)
      }
      startSilence()
      current.onopen = () => {
        if (ended) return
        opened = true
        attempt = 0
        // Messages sent while the socket was down are not replayed: refetch instead.
        if (wasConnected) void client.invalidateQueries()
        wasConnected = true
      }
      current.onmessage = (event) => {
        // What a replaced socket still brings may be older than what the window knows.
        if (ended) return
        const heard = () => {
          startSilence()
          startGrace()
        }
        if (told) heard()
        let message: {
          type?: string
          /** Of a book message: the book's id. */
          id?: string
          entity?: string
          /** Of a change message: the row's uid. */
          uid?: string
          status?: ImportStatus
          state?: BookStatus['state']
          encrypted?: boolean
          recoveryKeyPending?: boolean
          replacements?: number
          stateNumber?: number
          passwordChanges?: number
          newBook?: boolean
          plainCopyLeft?: boolean
        }
        try {
          message = JSON.parse(String(event.data))
        } catch {
          return
        }
        // The book's state: sent on connect and on each change; the only news while locked.
        if (message.type === 'book' && message.state && typeof message.encrypted === 'boolean') {
          noteShownBook(message.id)
          // The window learned meanwhile that it shows another: this socket is for the wrong one.
          if (message.id !== undefined && message.id !== shownBook()) return current.close()
          socketMessages++
          bookMessages++
          applyBookStatus(client, {
            state: message.state,
            encrypted: message.encrypted,
            recoveryKeyPending: message.recoveryKeyPending,
            replacements: message.replacements,
            stateNumber: message.stateNumber,
            passwordChanges: message.passwordChanges,
            newBook: message.newBook,
            plainCopyLeft: message.plainCopyLeft,
          })
          told = true
          heard()
          setOutOfReach(false)
          return
        }
        // Another window, or this one, changed a security: read what shows securities again.
        if (message.type === 'change' && message.entity === 'security') {
          for (const key of ['securities', 'investments', 'investment-transactions', 'portfolio']) {
            void client.invalidateQueries({ queryKey: [key] })
          }
          return
        }
        // A schedule changed, or one of its bills was entered: by a window, or by the server when due.
        if (message.type === 'change' && message.entity === 'schedule') {
          refreshAfterBill(client)
          // An editor open on it reads it again but keeps what it first read, so nothing typed is
          // lost and its next save is refused as stale.
          void client.invalidateQueries({ queryKey: ['schedule', message.uid] })
          for (const key of [
            'spending',
            'card-payment',
            'statement',
            'statements',
            'investments',
            'portfolio',
          ]) {
            void client.invalidateQueries({ queryKey: [key] })
          }
          return
        }
        // The book was renamed, or its choice to keep full account numbers changed.
        if (message.type === 'change' && message.entity === 'book') {
          for (const key of [BOOKS_KEY, ACCOUNT_NUMBERS_KEY, ['account']]) {
            void client.invalidateQueries({ queryKey: key })
          }
          return
        }
        // A statement changed, and with it the cleared state of its account's transactions.
        if (message.type === 'change' && message.entity === 'statement') {
          const keys = [
            'register',
            'accounts',
            'account',
            'statement',
            'statements',
            'card-payment',
          ]
          for (const key of keys) {
            void client.invalidateQueries({ queryKey: [key] })
          }
          return
        }
        if (message.type !== 'import' || !message.status) return
        const status = message.status
        socketMessages++
        client.setQueryData<ImportInfo>(KEY, (old) => (old ? { ...old, status } : old))
        if (status.state === 'DONE') void client.invalidateQueries()
      }
      const end = () => {
        if (stopped || ended) return
        ended = true
        clearTimeout(silence)
        const again = () => {
          if (stopped || isUnauthorized()) return
          retry = setTimeout(connect, reconnectDelay(attempt++))
        }
        if (opened) return again()
        // Never opened: refused at the handshake or the server is away. Ask which.
        // The probe has a deadline, so a stalled request cannot stop the retries.
        probe = new AbortController()
        const timer = setTimeout(() => probe?.abort(), PROBE_MS)
        fetch('/api/session', { signal: probe.signal }).then(
          (r) => {
            clearTimeout(timer)
            if (r.status === 401) return refused()
            // The server is there but took no socket for this book: it may not have it any more.
            if (r.ok) void client.invalidateQueries({ queryKey: BOOK_STATE_KEY })
            again()
          },
          () => {
            clearTimeout(timer)
            again()
          },
        )
      }
      current.onclose = (event) => {
        // Signed out here or in another tab, expired, or the account was removed.
        if (event?.code === SOCKET_SESSION_ENDED && !ended) refused()
        end()
      }
    }
    startGrace()
    connect()
    return () => {
      stopped = true
      clearTimeout(retry)
      clearTimeout(grace)
      clearTimeout(silence)
      probe?.abort()
      socket?.close()
    }
  }, [client])
  return outOfReach
}
