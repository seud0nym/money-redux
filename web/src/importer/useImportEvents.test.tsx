import { QueryClientProvider, useQueries } from '@tanstack/react-query'
import { act, render, screen } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { resetUnauthorized, useUnauthorized } from '../api/session'
import { BOOK_STATE_KEY } from '../book/useBook'
import { createI18n } from '../i18n'
import { CHANGE_BATCH_MS, reconnectDelay, useImportEvents } from './useImport'

class FakeSocket {
  static all: FakeSocket[] = []
  onopen: (() => void) | null = null
  onmessage: ((e: { data: string }) => void) | null = null
  onclose: ((e?: { code: number }) => void) | null = null
  url: string
  constructor(url: string) {
    this.url = url
    FakeSocket.all.push(this)
  }
  close() {}
}

function Probe() {
  useImportEvents()
  return useUnauthorized() ? <p>{createI18n('en').t('errors.UNAUTHORIZED')}</p> : null
}

function mount() {
  return render(
    <I18nextProvider i18n={createI18n('en')}>
      <QueryClientProvider client={createQueryClient()}>
        <Probe />
      </QueryClientProvider>
    </I18nextProvider>,
  )
}

const flush = () => act(async () => {})

describe('the window WebSocket', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    FakeSocket.all = []
    resetUnauthorized()
    vi.stubGlobal('WebSocket', FakeSocket)
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('connects to /api/ws on the same origin on load', () => {
    mount()
    expect(FakeSocket.all).toHaveLength(1)
    expect(FakeSocket.all[0].url).toBe(`ws://${window.location.host}/api/ws`)
  })

  it('reconnects after a drop, with a growing wait that is capped under the grace period', async () => {
    mount()
    act(() => FakeSocket.all[0].onopen?.())
    act(() => FakeSocket.all[0].onclose?.())
    await act(() => vi.advanceTimersByTimeAsync(reconnectDelay(0) - 1))
    expect(FakeSocket.all).toHaveLength(1)
    await act(() => vi.advanceTimersByTimeAsync(1))
    expect(FakeSocket.all).toHaveLength(2)

    // The server is away: connection attempts fail without ever opening.
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('down')))
    const waits = []
    for (let i = 0; i < 6; i++) {
      const before = FakeSocket.all.length
      act(() => FakeSocket.all[before - 1].onclose?.())
      await flush()
      let waited = 0
      while (FakeSocket.all.length === before) {
        await act(() => vi.advanceTimersByTimeAsync(100))
        waited += 100
      }
      waits.push(waited)
    }
    expect(waits[0]).toBeGreaterThanOrEqual(2000)
    expect(waits.every((w) => w >= 1000 && w <= 5000)).toBe(true)
    expect(waits[5]).toBeGreaterThanOrEqual(waits[1])
    expect(reconnectDelay(99)).toBeLessThan(15_000)
  })

  it('starts the waits again from the first after a connection that opened', async () => {
    mount()
    act(() => FakeSocket.all[0].onopen?.())
    act(() => FakeSocket.all[0].onclose?.())
    await act(() => vi.advanceTimersByTimeAsync(reconnectDelay(0)))
    act(() => FakeSocket.all[1].onopen?.())
    act(() => FakeSocket.all[1].onclose?.())
    await act(() => vi.advanceTimersByTimeAsync(reconnectDelay(0)))
    expect(FakeSocket.all).toHaveLength(3)
  })

  it('stops and shows the translated message when the server answers 401', async () => {
    const asked = vi.fn().mockResolvedValue({ status: 401 })
    vi.stubGlobal('fetch', asked)
    mount()
    act(() => FakeSocket.all[0].onclose?.())
    await flush()
    expect(asked).toHaveBeenCalledWith('/api/session', expect.anything())
    expect(
      screen.getByText('This window is no longer connected to the app. Open the app again.'),
    ).toBeInTheDocument()
    await act(() => vi.advanceTimersByTimeAsync(60_000))
    expect(FakeSocket.all).toHaveLength(1)
  })

  it('stops, and asks for the sign-in again, when the server closes it with the session', async () => {
    const fetched = vi.fn()
    vi.stubGlobal('fetch', fetched)
    mount()
    act(() => FakeSocket.all[0].onopen?.())
    act(() => FakeSocket.all[0].onclose?.({ code: 4401 }))
    expect(screen.getByText(createI18n('en').t('errors.UNAUTHORIZED'))).toBeInTheDocument()
    await act(() => vi.advanceTimersByTimeAsync(60_000))
    expect(FakeSocket.all).toHaveLength(1)
    expect(fetched).not.toHaveBeenCalled()
  })

  it('does not end a new session when the socket of the last one is closed late', () => {
    mount()
    act(() => FakeSocket.all[0].onopen?.())
    act(resetUnauthorized)
    act(() => FakeSocket.all[0].onclose?.({ code: 4401 }))
    expect(screen.queryByText(createI18n('en').t('errors.UNAUTHORIZED'))).not.toBeInTheDocument()
  })

  it('keeps trying when the refused handshake was not a 401', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ status: 503 }))
    mount()
    act(() => FakeSocket.all[0].onclose?.())
    await flush()
    await act(() => vi.advanceTimersByTimeAsync(reconnectDelay(0)))
    expect(FakeSocket.all).toHaveLength(2)
  })

  it('keeps reconnecting when the session request never answers', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(
        (_url: string, init: RequestInit) =>
          new Promise((_, reject) =>
            init.signal?.addEventListener('abort', () =>
              reject(new DOMException('', 'AbortError')),
            ),
          ),
      ),
    )
    mount()
    act(() => FakeSocket.all[0].onclose?.())
    await act(() => vi.advanceTimersByTimeAsync(3000 + reconnectDelay(0)))
    expect(FakeSocket.all).toHaveLength(2)
  })

  it('keeps every field of a book state, the password changes among them', () => {
    const client = createQueryClient()
    render(
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <Probe />
        </QueryClientProvider>
      </I18nextProvider>,
    )
    const state = {
      state: 'UNLOCKED',
      encrypted: true,
      recoveryKeyPending: false,
      replacements: 0,
      stateNumber: 2,
      passwordChanges: 1,
    }
    act(() => FakeSocket.all[0].onmessage?.({ data: JSON.stringify({ type: 'book', ...state }) }))
    expect(client.getQueryData(BOOK_STATE_KEY)).toMatchObject(state)
  })

  it('refetches securities, investments and the portfolio when a security changes elsewhere', () => {
    const client = createQueryClient()
    render(
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <Probe />
        </QueryClientProvider>
      </I18nextProvider>,
    )
    const keys = ['securities', 'investments', 'investment-transactions', 'portfolio', 'accounts']
    for (const key of keys) client.setQueryData([key], [])
    const invalidated = () => keys.filter((k) => client.getQueryState([k])?.isInvalidated)
    const send = (message: object) =>
      act(() => FakeSocket.all[0].onmessage?.({ data: JSON.stringify(message) }))

    send({ type: 'change', entity: 'security', uid: 'CANARY-uid', action: 'updated' })
    expect(invalidated()).toEqual(keys.slice(0, 4))
  })

  it('refetches registers and balances when a statement changes elsewhere', () => {
    const client = createQueryClient()
    render(
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <Probe />
        </QueryClientProvider>
      </I18nextProvider>,
    )
    const keys = ['register', 'accounts', 'account', 'securities']
    for (const key of keys) client.setQueryData([key], [])
    const message = { type: 'change', entity: 'statement', uid: 'CANARY-uid', action: 'updated' }

    act(() => FakeSocket.all[0].onmessage?.({ data: JSON.stringify(message) }))

    expect(keys.filter((k) => client.getQueryState([k])?.isInvalidated)).toEqual([
      'register',
      'accounts',
      'account',
    ])
  })

  it('reads the choice to keep full account numbers again when another window changes the book', () => {
    const client = createQueryClient()
    render(
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <Probe />
        </QueryClientProvider>
      </I18nextProvider>,
    )
    const keys = ['account-numbers', 'account', 'securities']
    for (const key of keys) client.setQueryData([key], [])
    const message = { type: 'change', entity: 'book', uid: 'CANARY-uid', action: 'updated' }

    act(() => FakeSocket.all[0].onmessage?.({ data: JSON.stringify(message) }))

    expect(keys.filter((k) => client.getQueryState([k])?.isInvalidated)).toEqual(keys.slice(0, 2))
  })

  it('refetches bills, the forecast, registers and balances when a schedule changes', () => {
    const client = createQueryClient()
    render(
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <Probe />
        </QueryClientProvider>
      </I18nextProvider>,
    )
    const refreshed = [
      'bills',
      'forecast',
      'accounts',
      'account',
      'register',
      'spending',
      'card-payment',
      'statement',
      'statements',
      'investments',
      'portfolio',
    ]
    const keys = [...refreshed, 'securities']
    for (const key of keys) client.setQueryData([key], [])
    for (const uid of ['CANARY-uid', 'CANARY-other']) client.setQueryData(['schedule', uid], {})
    const message = { type: 'change', entity: 'schedule', uid: 'CANARY-uid', action: 'updated' }

    act(() => FakeSocket.all[0].onmessage?.({ data: JSON.stringify(message) }))

    expect(keys.filter((k) => client.getQueryState([k])?.isInvalidated)).toEqual(refreshed)
    expect(client.getQueryState(['schedule', 'CANARY-uid'])?.isInvalidated).toBe(true)
    expect(client.getQueryState(['schedule', 'CANARY-other'])?.isInvalidated).toBe(false)
  })

  describe('after a change that many pages show', () => {
    // What the page open in this window shows: each is read once as it mounts.
    const shown = [
      ['accounts'],
      ['account', 'CANARY-uid'],
      ['register', 'CANARY-uid'],
      ['forecast', null],
      ['statement', 'CANARY-uid'],
      ['investments'],
      ['bills'],
      ['payees', 'CANARY-q'],
      ['categories', 'CANARY-q'],
    ]

    async function watch() {
      const reads = shown.map(() => vi.fn(() => Promise.resolve([])))
      function Page() {
        useImportEvents()
        useQueries({ queries: shown.map((queryKey, i) => ({ queryKey, queryFn: reads[i] })) })
        return null
      }
      const client = createQueryClient()
      const page = render(
        <QueryClientProvider client={client}>
          <Page />
        </QueryClientProvider>,
      )
      await flush()
      return { client, page, counts: () => reads.map((read) => read.mock.calls.length) }
    }

    const send = (entity: string) => {
      const message = { type: 'change', entity, uid: 'CANARY-uid', action: 'updated' }
      act(() => FakeSocket.all[0].onmessage?.({ data: JSON.stringify(message) }))
    }
    const wait = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms))

    it.each(['transaction', 'account', 'payee', 'category'])(
      'reads what is on screen again: %s',
      async (entity) => {
        const { counts } = await watch()
        expect(counts()).toEqual(shown.map(() => 1))

        send(entity)
        await wait(CHANGE_BATCH_MS)

        expect(counts()).toEqual(shown.map(() => 2))
      },
    )

    it('reads again only what a change to the rows can alter', async () => {
      const client = createQueryClient()
      const keys = [
        'book-state',
        'books',
        'format-settings',
        'settings',
        'currencies',
        'accounts',
        'account-numbers',
      ]
      for (const key of keys) client.setQueryData([key], [])
      render(
        <QueryClientProvider client={client}>
          <Probe />
        </QueryClientProvider>,
      )

      send('transaction')
      await wait(CHANGE_BATCH_MS)

      expect(keys.filter((k) => client.getQueryState([k])?.isInvalidated)).toEqual([
        'accounts',
        'account-numbers',
      ])
    })

    it('reads once for many writes in a row, and again for one after', async () => {
      const { counts } = await watch()

      for (let i = 0; i < 5; i++) {
        send('transaction')
        await wait(CHANGE_BATCH_MS / 10)
      }
      send('account')
      await wait(CHANGE_BATCH_MS)
      expect(counts()).toEqual(shown.map(() => 2))

      send('transaction')
      await wait(CHANGE_BATCH_MS)
      expect(counts()).toEqual(shown.map(() => 3))
    })

    it('drops the read when the window goes away', async () => {
      const { client, page } = await watch()
      // With the page gone nothing would be read again whether the timer ran or not.
      const invalidate = vi.spyOn(client, 'invalidateQueries')

      send('transaction')
      page.unmount()
      await wait(CHANGE_BATCH_MS)

      expect(invalidate).not.toHaveBeenCalled()
    })
  })

  it('ignores a change to an entity it does not know', () => {
    const client = createQueryClient()
    render(
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <Probe />
        </QueryClientProvider>
      </I18nextProvider>,
    )
    client.setQueryData(['bills'], [])
    client.setQueryData(['schedule', 'CANARY-uid'], {})
    const message = { type: 'change', entity: 'CANARY-later', uid: 'CANARY-uid', action: 'updated' }

    act(() => FakeSocket.all[0].onmessage?.({ data: JSON.stringify(message) }))

    expect(
      client
        .getQueryCache()
        .findAll()
        .map((q) => q.state.isInvalidated),
    ).toEqual([false, false])
  })

  describe('after a reconnect', () => {
    const keys = ['register', 'accounts', 'import', 'books']

    const setup = () => {
      const client = createQueryClient()
      render(
        <I18nextProvider i18n={createI18n('en')}>
          <QueryClientProvider client={client}>
            <Probe />
          </QueryClientProvider>
        </I18nextProvider>,
      )
      for (const key of keys) client.setQueryData([key], [])
      return () => keys.filter((k) => client.getQueryState([k])?.isInvalidated)
    }
    const number = (socket: number, n: number, day = '2025-01-01') =>
      act(() =>
        FakeSocket.all[socket].onmessage?.({
          data: JSON.stringify({ type: 'changeNumber', number: n, day }),
        }),
      )
    /** Drops the socket and opens the next. */
    const reconnect = async () => {
      act(() => FakeSocket.all.at(-1)?.onclose?.())
      await act(() => vi.advanceTimersByTimeAsync(reconnectDelay(0)))
      act(() => FakeSocket.all.at(-1)?.onopen?.())
    }
    /** Opens the first socket and tells it the number. */
    const open = (n: number) => {
      act(() => FakeSocket.all[0].onopen?.())
      number(0, n)
    }

    it('refetches everything when an import, or another change, was missed', async () => {
      const invalidated = setup()
      open(5)
      await reconnect()
      number(1, 6)
      expect(invalidated()).toEqual(keys)
    })

    it('refetches only what has no number when nothing was missed', async () => {
      const invalidated = setup()
      open(5)
      await reconnect()
      number(1, 5)
      expect(invalidated()).toEqual(['import', 'books'])
    })

    it('refetches for a change that was numbered while connected but not read', async () => {
      const invalidated = setup()
      open(5)
      // Such as another window's new transaction, which sends no message of what changed.
      number(0, 6)
      expect(invalidated()).toEqual([])
      await reconnect()
      number(1, 6)
      expect(invalidated()).toEqual(keys)
    })

    it('does not refetch again at the next reconnect', async () => {
      const client = createQueryClient()
      const invalidate = vi.spyOn(client, 'invalidateQueries')
      render(
        <I18nextProvider i18n={createI18n('en')}>
          <QueryClientProvider client={client}>
            <Probe />
          </QueryClientProvider>
        </I18nextProvider>,
      )
      const everything = () => invalidate.mock.calls.filter((c) => c.length === 0).length
      open(5)
      await reconnect()
      number(1, 6)
      expect(everything()).toBe(1)
      await reconnect()
      number(2, 6)
      expect(everything()).toBe(1)
    })

    it('refetches everything on a new day by the server, when what is due has changed', async () => {
      const invalidated = setup()
      open(5)
      // A later message of the new day does not make the window forget that it is behind.
      number(0, 5, '2025-01-02')
      await reconnect()
      number(1, 5, '2025-01-02')
      expect(invalidated()).toEqual(keys)
    })
  })

  it('stops reconnecting when the window goes away', async () => {
    const view = mount()
    view.unmount()
    act(() => FakeSocket.all[0].onclose?.())
    await act(() => vi.advanceTimersByTimeAsync(60_000))
    expect(FakeSocket.all).toHaveLength(1)
  })
})
