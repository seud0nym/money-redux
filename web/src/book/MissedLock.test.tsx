import { MantineProvider } from '@mantine/core'
import { MutationObserver, QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { useState } from 'react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { reconnectDelay, SOCKET_GRACE_MS, SOCKET_SILENCE_MS } from '../importer/useImport'
import { BookGate } from './BookGate'
import { SecuritySettings } from './SecuritySettings'

// Synthetic values only.
const CANARY = 'CANARY_BOOK_DATA_295'
const SHOWN_KEY = 'CANARY_RECOVERY_KEY_315'

const book = vi.hoisted(() => ({ state: {} as Record<string, unknown> }))
vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string) => ({
      data:
        path === '/api/book/state'
          ? { ...book.state, secretsAllowed: true }
          : path === '/api/book/machine-key'
            ? { present: false }
            : undefined,
      error: undefined,
    })),
    POST: vi.fn(async () => ({
      data: { recoveryKey: SHOWN_KEY, hex: 'CANARY_HEX_315' },
      error: undefined,
    })),
  },
}))

class FakeSocket {
  static all: FakeSocket[] = []
  static get last() {
    return FakeSocket.all[FakeSocket.all.length - 1]
  }
  onopen: (() => void) | null = null
  onmessage: ((e: { data: string }) => void) | null = null
  onclose: (() => void) | null = null
  constructor() {
    FakeSocket.all.push(this)
  }
  close = vi.fn()
}

const wait = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms))

function status(state: 'NO_BOOK' | 'LOCKED' | 'UNLOCKED', stateNumber: number) {
  return { state, encrypted: true, recoveryKeyPending: false, replacements: 0, stateNumber }
}

/** The server's state, as the window hears it over the socket it has. */
async function hear(state: ReturnType<typeof status>) {
  book.state = state
  act(() => FakeSocket.last.onmessage?.({ data: JSON.stringify({ type: 'book', ...state }) }))
  await wait(0)
}

/** The next try opens, and the server sends its state first. */
async function reconnect(state: ReturnType<typeof status>) {
  book.state = state
  await wait(reconnectDelay(0))
  act(() => FakeSocket.last.onopen?.())
  await hear(state)
}

/** The server's regular message, which has nothing in it, for as long as given. */
async function alive(ms: number) {
  for (let passed = 0; passed < ms; passed += 3000) {
    await wait(3000)
    act(() => FakeSocket.last.onmessage?.({ data: '{"type":"alive"}' }))
  }
}

const drop = () => act(() => FakeSocket.last.onclose?.())

/** A window that shows the book's data, holds it in its cache, and has sent some. */
async function openWindow(state = status('UNLOCKED', 7)) {
  book.state = state
  const client = createQueryClient()
  const mounted = vi.fn()
  function Page() {
    // Runs once for each time the page is made.
    useState(mounted)
    return <p>{CANARY}</p>
  }
  render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            <BookGate>
              <Page />
            </BookGate>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  await wait(0)
  act(() => FakeSocket.last.onopen?.())
  await hear(state)
  await fill(client)
  return { client, mounted }
}

async function fill(client: ReturnType<typeof createQueryClient>) {
  client.setQueryData(['accounts'], [CANARY])
  await act(() =>
    new MutationObserver(client, { mutationFn: async (sent: string) => sent }).mutate(CANARY),
  )
}

function holdsBookData(client: ReturnType<typeof createQueryClient>) {
  const queries = client.getQueryData(['accounts']) !== undefined
  const mutations = client.getMutationCache().getAll().length > 0
  expect(queries).toBe(mutations)
  return queries
}

describe('a window that was disconnected while the book locked', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    FakeSocket.all = []
    vi.stubGlobal('WebSocket', FakeSocket)
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('down')))
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('drops the book’s data and makes its screens afresh after a missed lock and unlock', async () => {
    const { client, mounted } = await openWindow()
    expect(screen.getByText(CANARY)).toBeInTheDocument()
    expect(holdsBookData(client)).toBe(true)
    expect(mounted).toHaveBeenCalledTimes(1)

    drop()
    await reconnect(status('UNLOCKED', 9))
    expect(holdsBookData(client)).toBe(false)
    expect(mounted).toHaveBeenCalledTimes(2)
    expect(screen.getByText(CANARY)).toBeInTheDocument()
  })

  it('drops it too when the state route tells it first', async () => {
    const { client, mounted } = await openWindow()
    drop()
    book.state = status('UNLOCKED', 9)
    await wait(reconnectDelay(0))
    // The socket opens, so the window asks for everything again, before its first message.
    act(() => FakeSocket.last.onopen?.())
    await wait(0)
    expect(holdsBookData(client)).toBe(false)
    expect(mounted).toHaveBeenCalledTimes(2)
  })

  it('keeps everything when the book stayed open', async () => {
    const { client, mounted } = await openWindow()
    drop()
    await reconnect(status('UNLOCKED', 7))
    expect(holdsBookData(client)).toBe(true)
    expect(mounted).toHaveBeenCalledTimes(1)
  })

  it('keeps what it fetched after an unlock it did hear of', async () => {
    const { client } = await openWindow(status('LOCKED', 6))
    await hear(status('UNLOCKED', 7))
    await fill(client)
    await hear(status('UNLOCKED', 7))
    expect(holdsBookData(client)).toBe(true)
  })

  it('shows none of the book during a long outage, until the server sends its state', async () => {
    const { client } = await openWindow()
    drop()
    await wait(SOCKET_GRACE_MS - 1)
    expect(screen.getByText(CANARY)).toBeInTheDocument()
    await wait(1)
    expect(screen.queryByText(CANARY)).toBeNull()
    expect(screen.getByLabelText('Opening the book')).toBeInTheDocument()
    expect(holdsBookData(client)).toBe(false)

    // Still away after more tries: the grace period does not start again with each.
    drop()
    await wait(SOCKET_GRACE_MS / 2)
    drop()
    await wait(SOCKET_GRACE_MS / 2)
    expect(screen.queryByText(CANARY)).toBeNull()

    // Open, but its state is not known until the first message.
    act(() => FakeSocket.last.onopen?.())
    await wait(0)
    expect(screen.queryByText(CANARY)).toBeNull()
    await hear(status('UNLOCKED', 7))
    expect(screen.getByText(CANARY)).toBeInTheDocument()
  })

  it('counts an outage from its start, over tries that fail', async () => {
    await openWindow()
    drop()
    await wait(reconnectDelay(0))
    drop()
    await wait(SOCKET_GRACE_MS - reconnectDelay(0) - 1)
    expect(screen.getByText(CANARY)).toBeInTheDocument()
    await wait(1)
    expect(screen.queryByText(CANARY)).toBeNull()
  })

  it('shows the app throughout brief outages, however many', async () => {
    const { mounted } = await openWindow()
    for (let i = 0; i < 4; i++) {
      drop()
      await wait(SOCKET_GRACE_MS / 2)
      expect(screen.getByText(CANARY)).toBeInTheDocument()
      act(() => FakeSocket.last.onopen?.())
      await hear(status('UNLOCKED', 7))
    }
    await alive(SOCKET_GRACE_MS * 2)
    expect(screen.getByText(CANARY)).toBeInTheDocument()
    expect(mounted).toHaveBeenCalledTimes(1)
  })

  it('keeps a socket that brings nothing but the server’s regular message', async () => {
    const { client } = await openWindow()
    await alive(60_000)
    expect(FakeSocket.all).toHaveLength(1)
    expect(screen.getByText(CANARY)).toBeInTheDocument()
    expect(holdsBookData(client)).toBe(true)
  })

  it('replaces a socket that goes silent without closing, and hides the app if that fails', async () => {
    const { client } = await openWindow()
    await alive(3000)
    const dead = FakeSocket.last
    await wait(SOCKET_SILENCE_MS - 1)
    expect(dead.close).not.toHaveBeenCalled()
    await wait(1)
    expect(dead.close).toHaveBeenCalled()
    await wait(reconnectDelay(0))
    expect(FakeSocket.all).toHaveLength(2)
    expect(screen.getByText(CANARY)).toBeInTheDocument()

    // The new one brings nothing either: the outage counts from the last message heard.
    await wait(SOCKET_GRACE_MS - SOCKET_SILENCE_MS - reconnectDelay(0))
    expect(screen.queryByText(CANARY)).toBeNull()
    expect(holdsBookData(client)).toBe(false)

    // What the dead one brings late says nothing of now; its late close opens no third.
    act(() => {
      const late = JSON.stringify({ type: 'book', ...status('UNLOCKED', 7) })
      dead.onmessage?.({ data: late })
      dead.onclose?.()
    })
    await wait(reconnectDelay(0))
    expect(screen.queryByText(CANARY)).toBeNull()
    expect(FakeSocket.all).toHaveLength(2)

    act(() => FakeSocket.last.onopen?.())
    await hear(status('LOCKED', 8))
    expect(screen.getByLabelText('Password')).toBeInTheDocument()
  })

  it('takes no other message for the book’s state after a reconnect', async () => {
    await openWindow()
    drop()
    await wait(reconnectDelay(0))
    act(() => FakeSocket.last.onopen?.())
    await alive(SOCKET_GRACE_MS)
    expect(screen.queryByText(CANARY)).toBeNull()
    // The socket that never told it was replaced by one that may.
    expect(FakeSocket.all.length).toBeGreaterThan(2)
    await hear(status('UNLOCKED', 7))
    expect(screen.getByText(CANARY)).toBeInTheDocument()
  })

  it('shows the app again when a stalled socket is replaced in time', async () => {
    const { client, mounted } = await openWindow()
    await wait(SOCKET_SILENCE_MS)
    await reconnect(status('UNLOCKED', 7))
    await alive(SOCKET_GRACE_MS)
    expect(screen.getByText(CANARY)).toBeInTheDocument()
    expect(mounted).toHaveBeenCalledTimes(1)
    expect(holdsBookData(client)).toBe(true)
  })

  it('leaves the unlock screen as it is during an outage', async () => {
    await openWindow(status('LOCKED', 6))
    drop()
    await wait(SOCKET_GRACE_MS * 2)
    expect(screen.getByLabelText('Password')).toBeInTheDocument()
  })
})

describe('a recovery key shown in Settings, replaced from another window', () => {
  beforeEach(() => {
    FakeSocket.all = []
    vi.stubGlobal('WebSocket', FakeSocket)
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('down')))
  })
  afterEach(() => vi.unstubAllGlobals())

  /** A window with the key on screen, under state number 7. */
  async function showKey() {
    book.state = status('UNLOCKED', 7)
    render(
      <MantineProvider>
        <I18nextProvider i18n={createI18n('en')}>
          <QueryClientProvider client={createQueryClient()}>
            <MemoryRouter>
              <BookGate>
                <SecuritySettings />
              </BookGate>
            </MemoryRouter>
          </QueryClientProvider>
        </I18nextProvider>
      </MantineProvider>,
    )
    await waitFor(() => expect(FakeSocket.all).not.toHaveLength(0))
    act(() => FakeSocket.last.onopen?.())
    push(status('UNLOCKED', 7))
    await userEvent.type(await screen.findByLabelText('Password'), 'CANARY_PASSWORD')
    await userEvent.click(screen.getByRole('button', { name: 'Show recovery key' }))
    expect(await screen.findByText(SHOWN_KEY)).toBeInTheDocument()
  }

  function push(state: ReturnType<typeof status>) {
    book.state = state
    act(() => FakeSocket.last.onmessage?.({ data: JSON.stringify({ type: 'book', ...state }) }))
  }

  // A re-key takes the book through REKEYING and back, so a window that hears neither finds the
  // state number two on.
  it('is hidden when only the status after the change arrives', async () => {
    await showKey()
    push(status('UNLOCKED', 9))
    await waitFor(() => expect(screen.queryByText(SHOWN_KEY)).toBeNull())
    expect(screen.getByRole('button', { name: 'Show recovery key' })).toBeInTheDocument()
  })

  it('is hidden after a reconnect that missed the change', async () => {
    await showKey()
    drop()
    book.state = status('UNLOCKED', 9)
    await waitFor(() => expect(FakeSocket.all).toHaveLength(2), { timeout: 5000 })
    act(() => FakeSocket.last.onopen?.())
    push(status('UNLOCKED', 9))
    await waitFor(() => expect(screen.queryByText(SHOWN_KEY)).toBeNull())
  })

  it('stays after a reconnect when nothing changed', async () => {
    await showKey()
    drop()
    await waitFor(() => expect(FakeSocket.all).toHaveLength(2), { timeout: 5000 })
    act(() => FakeSocket.last.onopen?.())
    push(status('UNLOCKED', 7))
    expect(screen.getByText(SHOWN_KEY)).toBeInTheDocument()
  })
})
