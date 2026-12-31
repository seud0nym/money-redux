import { MantineProvider } from '@mantine/core'
import { QueryClientProvider, useQuery } from '@tanstack/react-query'
import { act, render, renderHook, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter, useLocation } from 'react-router-dom'
import { api } from '../api/client'
import type { ApiError } from '../api/errors'
import { createQueryClient } from '../api/queryClient'
import { markUnauthorized, resetUnauthorized } from '../api/session'
import { bookKey, shownBook, turnToBook } from '../api/whichBook'
import { useCollapsed } from '../app/useCollapsed'
import { createI18n } from '../i18n'
import { useStartImport } from '../importer/useImport'
import { SignInGate } from '../signin/SignInGate'
import { BookGate } from './BookGate'
import { Secret, setRekeyDone, useRekeyDone } from './useBook'

/** A server with several books, as the requests of the typed client reach it. */
const server = vi.hoisted(() => {
  type Book = { id: string; name: string | null; state: string }
  const fake = {
    books: [] as Book[],
    current: null as string | null,
    oneAtATime: false,
    /** Each request as `METHOD path`, with the book it names. */
    requests: [] as [string, string | null][],
    /** Held back until it resolves: the answers of this address, or of the accounts of this book. */
    held: new Map<string, Promise<void>>(),
  }
  const answer = (status: number, body: unknown) =>
    new Response(JSON.stringify(body), {
      status,
      headers: { 'Content-Type': 'application/json' },
    })
  const error = (status: number, code: string, params = {}) => answer(status, { code, params })
  const stateOf = (b: Book) => ({
    id: b.id,
    state: b.state === 'OPEN' ? 'UNLOCKED' : b.state === 'LOCKED' ? 'LOCKED' : 'CLOSED',
    encrypted: false,
    secretsAllowed: true,
    signedIn: false,
  })
  const NativeRequest = globalThis.Request
  // Node has no page for a relative address to be of.
  globalThis.Request = class extends NativeRequest {
    constructor(input: string | URL | Request, init?: RequestInit) {
      super(typeof input === 'string' ? new URL(input, 'http://canary.local') : input, init)
    }
  } as typeof Request
  globalThis.fetch = (async (input: Request | string) => {
    if (typeof input === 'string') {
      // The upload is not one of the typed client's.
      await fake.held.get(input)
      return answer(200, { state: 'RUNNING', claimToken: 'CANARY_CLAIM' })
    }
    const path = new URL(input.url).pathname
    const id = input.headers.get('X-MoneyRedux-Book')
    fake.requests.push([`${input.method} ${path}`, id])
    await fake.held.get(path)
    if (path === '/api/books') {
      const { books, current, oneAtATime } = fake
      return answer(200, { books, current, oneAtATime })
    }
    const opened = /^\/api\/books\/(.+)\/open$/.exec(path)?.[1]
    if (opened) {
      const book = fake.books.find((b) => b.id === opened)!
      if (book.state === 'UNREADABLE') {
        return error(409, 'BOOK_OPEN_FAILED', { problem: 'UNREADABLE' })
      }
      fake.books.forEach((b) => (b.state = b === book ? 'OPEN' : 'CLOSED'))
      fake.current = opened
      return answer(200, stateOf(book))
    }
    const named = id === null ? fake.books : fake.books.filter((b) => b.id === id)
    if (id === null && named.length !== 1) return error(400, 'BOOK_NOT_NAMED')
    if (named.length === 0) return error(404, 'NOT_FOUND')
    if (path === '/api/book/state') return answer(200, stateOf(named[0]))
    await fake.held.get(named[0].id)
    return answer(200, { accounts: [{ name: `CANARY_ACCOUNT_OF_${named[0].id}` }] })
  }) as typeof fetch
  return fake
})

class FakeSocket {
  static all: FakeSocket[] = []
  onopen: (() => void) | null = null
  onmessage: ((e: { data: string }) => void) | null = null
  onclose: (() => void) | null = null
  closed = false
  url: string
  constructor(url: string) {
    this.url = url
    FakeSocket.all.push(this)
  }
  close() {
    this.closed = true
  }
  static get query() {
    return new URL(FakeSocket.all.at(-1)!.url).search
  }
}

const WAITING = 'CANARY_WAITING'
const COLLAPSED = 'collapsed'
const EXPANDED = 'expanded'

function Page() {
  const { data } = useQuery({
    queryKey: ['accounts'],
    queryFn: async () => (await api.GET('/api/accounts')).data as { accounts: { name: string }[] },
  })
  const collapse = useCollapsed('canary.collapsed')
  return (
    <>
      <p>{data?.accounts[0].name ?? WAITING}</p>
      <p>{useLocation().pathname}</p>
      <p>{useRekeyDone()}</p>
      <button onClick={() => collapse.toggle('group')}>
        {collapse.isCollapsed('group') ? COLLAPSED : EXPANDED}
      </button>
    </>
  )
}

function mount() {
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={createQueryClient()}>
          <MemoryRouter initialEntries={['/accounts/canary']}>
            <SignInGate>
              <BookGate>
                <Page />
              </BookGate>
            </SignInGate>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const book = (id: string, state: string, name: string | null = `CANARY_NAME_${id}`) => ({
  id,
  name,
  state,
})
const row = async (name: string) => (await screen.findByText(name)).closest('li')!

describe('a window with several books on the server', () => {
  beforeEach(() => {
    sessionStorage.clear()
    localStorage.clear()
    turnToBook(undefined)
    FakeSocket.all = []
    vi.stubGlobal('WebSocket', FakeSocket)
    Object.assign(server, {
      books: [book('a', 'OPEN'), book('b', 'OPEN')],
      current: null,
      oneAtATime: false,
      requests: [],
      held: new Map(),
    })
  })
  afterEach(() => vi.unstubAllGlobals())

  it('names no book until it knows the only one there is, and then names it every time', async () => {
    server.books = [book('a', 'OPEN')]
    mount()
    await screen.findByText('CANARY_ACCOUNT_OF_a')
    expect(server.requests).toEqual([
      ['GET /api/book/state', null],
      ['GET /api/accounts', 'a'],
    ])
    expect(sessionStorage.getItem('moneyredux.book')).toBe('a')
  })

  it('shows the book used last, over a socket for that book', async () => {
    server.current = 'b'
    mount()
    await screen.findByText('CANARY_ACCOUNT_OF_b')
    expect(server.requests.at(-1)).toEqual(['GET /api/accounts', 'b'])
    // The window was opened at this address, which may well be of this book.
    expect(screen.getByText('/accounts/canary')).toBeInTheDocument()
    expect(FakeSocket.query).toBe('?book=b')
    expect(FakeSocket.all.slice(0, -1).every((s) => s.closed)).toBe(true)
  })

  it('says why the list is empty for someone no book is shared with', async () => {
    server.books = []
    mount()
    expect(await screen.findByText(/There is no book you can open/)).toBeInTheDocument()
    expect(screen.queryByText('Choose the book to open.')).not.toBeInTheDocument()
    expect(FakeSocket.query).toBe('?book=none')
  })

  it('shows the list when it cannot tell, and then the book picked, on its first page', async () => {
    server.books.push(book('c', 'LOCKED', null), book('d', 'NOT_SERVED'), book('e', 'IN_USE'))
    mount()
    const second = await row('CANARY_NAME_b')
    expect(FakeSocket.query).toBe('?book=none')
    expect(screen.queryByText(/CANARY_ACCOUNT/)).not.toBeInTheDocument()
    expect(within(await row('Book without a name yet')).getByText('Locked')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Open CANARY_NAME_d' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Open CANARY_NAME_e' })).toBeDisabled()

    await userEvent.click(within(second).getByRole('button', { name: /^Open / }))

    await screen.findByText('CANARY_ACCOUNT_OF_b')
    expect(screen.getByText('/')).toBeInTheDocument()
    expect(FakeSocket.query).toBe('?book=b')
    expect(server.requests.some(([what]) => what.startsWith('POST'))).toBe(false)
  })

  it('opens a book in standalone before it shows it, and stays on the list if that fails', async () => {
    server.oneAtATime = true
    server.books = [book('a', 'CLOSED'), book('b', 'UNREADABLE')]
    mount()
    await userEvent.click(
      within(await row('CANARY_NAME_b')).getByRole('button', { name: /^Open / }),
    )
    expect(await screen.findByRole('alert')).toHaveTextContent('could not be opened')
    expect(screen.getByText('Its file cannot be read')).toBeInTheDocument()

    await userEvent.click(
      within(await row('CANARY_NAME_a')).getByRole('button', { name: /^Open / }),
    )
    await screen.findByText('CANARY_ACCOUNT_OF_a')
    expect(server.requests.filter(([what]) => what.startsWith('POST'))).toEqual([
      ['POST /api/books/b/open', null],
      ['POST /api/books/a/open', null],
    ])
  })

  it('turns to the list when its book is closed in another window, and drops what it held', async () => {
    server.oneAtATime = true
    server.books = [book('a', 'OPEN'), book('b', 'CLOSED')]
    server.current = 'a'
    mount()
    await screen.findByText('CANARY_ACCOUNT_OF_a')
    server.books = [book('a', 'CLOSED'), book('b', 'OPEN')]
    server.current = 'b'
    const closed = { type: 'book', id: 'a', state: 'CLOSED', encrypted: false }
    act(() => FakeSocket.all.at(-1)!.onmessage?.({ data: JSON.stringify(closed) }))

    await userEvent.click(
      within(await row('CANARY_NAME_b')).getByRole('button', { name: /^Open / }),
    )

    await screen.findByText('CANARY_ACCOUNT_OF_b')
    expect(screen.queryByText('CANARY_ACCOUNT_OF_a')).not.toBeInTheDocument()
    // It was open already.
    expect(server.requests.some(([what]) => what.startsWith('POST'))).toBe(false)
  })

  it('takes no news and no late answer of another book for its own', async () => {
    server.current = 'a'
    let release = () => {}
    server.held.set('a', new Promise((resolve) => (release = resolve)))
    mount()
    await screen.findByText(WAITING)
    act(() => turnToBook('b', true))
    await screen.findByText('CANARY_ACCOUNT_OF_b')
    await act(async () => release())
    const locked = { type: 'book', id: 'a', state: 'LOCKED', encrypted: true }
    act(() => FakeSocket.all.at(-1)!.onmessage?.({ data: JSON.stringify(locked) }))
    expect(screen.getByText('CANARY_ACCOUNT_OF_b')).toBeInTheDocument()
  })

  it('starts as a new window does when the server no longer has its book', async () => {
    turnToBook('gone')
    server.current = 'b'
    mount()
    await screen.findByText('CANARY_ACCOUNT_OF_b')
    expect(server.requests[0]).toEqual(['GET /api/book/state', 'gone'])
    expect(screen.getByText('/')).toBeInTheDocument()
  })

  it.each([
    ['stays in its book', false],
    ['has turned to another', true],
  ])('hears that its import started only if it %s', async (_, turns) => {
    turnToBook('a')
    let release = () => {}
    server.held.set('/api/import', new Promise((resolve) => (release = resolve)))
    const onStarted = vi.fn()
    const onUploading = vi.fn()
    const { result } = renderHook(() => useStartImport({ onStarted, onUploading }), {
      wrapper: ({ children }) => (
        <QueryClientProvider client={createQueryClient()}>{children}</QueryClientProvider>
      ),
    })
    const upload = result.current.mutateAsync({
      file: new File(['CANARY'], 'canary.mny'),
      password: new Secret(''),
      confirmOwnFile: false,
      confirmOlder: false,
      confirmRemovals: null,
    })
    const answered = upload.then(
      () => 'started',
      (e: ApiError) => e.code,
    )
    await waitFor(() => expect(onUploading).toHaveBeenCalledWith(true))
    if (turns) act(() => turnToBook('b', true))
    await act(async () => release())
    expect(await answered).toBe(turns ? 'BOOK_CLOSED' : 'started')
    expect(onStarted).toHaveBeenCalledTimes(turns ? 0 : 1)
  })

  it('says nothing in one book of a change of keys made in another', async () => {
    turnToBook('a')
    mount()
    await screen.findByText('CANARY_ACCOUNT_OF_a')
    act(() => setRekeyDone('passwordChanged'))
    expect(screen.getByText('passwordChanged')).toBeInTheDocument()
    act(() => turnToBook('b', true))
    await screen.findByText('CANARY_ACCOUNT_OF_b')
    expect(screen.queryByText('passwordChanged')).not.toBeInTheDocument()
    act(() => turnToBook('a', true))
    expect(await screen.findByText('passwordChanged')).toBeInTheDocument()
  })

  it('forgets its book when the session ends, for whoever signs in next', async () => {
    turnToBook('a')
    mount()
    await screen.findByText('CANARY_ACCOUNT_OF_a')
    server.current = 'b'
    act(markUnauthorized)
    expect(shownBook()).toBeUndefined()
    expect(sessionStorage.getItem('moneyredux.book')).toBeNull()
    act(resetUnauthorized)
    await screen.findByText('CANARY_ACCOUNT_OF_b')
  })

  it.each([
    ['of its book', '/api/book/state', 'a'],
    ['of the book used last', '/api/books', undefined],
  ])('takes no late news %s once the session has ended', async (_, path, shown) => {
    turnToBook(shown)
    server.current = 'a'
    let release = () => {}
    server.held.set(path, new Promise((resolve) => (release = resolve)))
    mount()
    await waitFor(() => expect(server.requests.at(-1)![0]).toBe(`GET ${path}`))
    act(markUnauthorized)
    await act(async () => release())
    expect(shownBook()).toBeUndefined()
    server.held.clear()
    server.current = 'b'
    act(resetUnauthorized)
    await screen.findByText('CANARY_ACCOUNT_OF_b')
  })

  it('keeps what the browser stores for one book apart from another’s', async () => {
    turnToBook('a')
    mount()
    await userEvent.click(await screen.findByText(EXPANDED))
    expect(screen.getByText(COLLAPSED)).toBeInTheDocument()
    act(() => turnToBook('b', true))
    expect(await screen.findByText(EXPANDED)).toBeInTheDocument()
    act(() => turnToBook('a', true))
    expect(await screen.findByText(COLLAPSED)).toBeInTheDocument()
    expect(bookKey('canary')).toBe('canary.a')
    await waitFor(() => expect(localStorage.getItem('canary.collapsed.a')).toBe('["group"]'))
    expect(localStorage.getItem('canary.collapsed.b')).toBeNull()
  })
})
