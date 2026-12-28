import { MantineProvider } from '@mantine/core'
import { QueryClientProvider, useQuery } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { useState } from 'react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom'
import { AccountScreen } from '../accounts/AccountForm'
import { api } from '../api/client'
import { createQueryClient } from '../api/queryClient'
import { turnToBook } from '../api/whichBook'
import { Shell } from '../app/Shell'
import { useUnsaved } from '../app/unsaved'
import { createI18n } from '../i18n'
import { AwaitFormatSettings, FormatSettingsProvider } from '../settings/FormatSettings'
import { SignInGate } from '../signin/SignInGate'
import { BookGate } from './BookGate'

/** A server with books, as the requests of the typed client reach it. */
const server = vi.hoisted(() => {
  type Book = { id: string; name: string | null; state: string; encrypted?: boolean }
  const fake = {
    books: [] as Book[],
    current: null as string | null,
    oneAtATime: false,
    codeNeeded: false,
    /** A book that is being made: it has a state and is in no list. */
    making: null as string | null,
    newBook: false,
    closeRefused: false,
    /** Each request as `METHOD path`, with the book it names. */
    requests: [] as [string, string | null][],
    posts: () => fake.requests.map(([what]) => what).filter((what) => what.startsWith('POST')),
  }
  const answer = (status: number, body: unknown) =>
    new Response(status === 204 ? null : JSON.stringify(body), {
      status,
      headers: { 'Content-Type': 'application/json' },
    })
  const error = (status: number, code: string) => answer(status, { code, params: {} })
  const stateOf = (id: string) => {
    const b = fake.books.find((b) => b.id === id)
    const state = !b
      ? 'NO_BOOK'
      : { OPEN: 'UNLOCKED', LOCKED: 'LOCKED', NOT_MADE: 'NO_BOOK' }[b.state]
    return {
      id,
      state: state ?? 'CLOSED',
      encrypted: b?.encrypted ?? false,
      newBook: fake.newBook,
      secretsAllowed: true,
      signedIn: !fake.oneAtATime,
    }
  }
  const NativeRequest = globalThis.Request
  // Node has no page for a relative address to be of.
  globalThis.Request = class extends NativeRequest {
    constructor(input: string | URL | Request, init?: RequestInit) {
      super(typeof input === 'string' ? new URL(input, 'http://canary.local') : input, init)
    }
  } as typeof Request
  globalThis.fetch = (async (input: Request | string) => {
    if (typeof input === 'string') return answer(200, {})
    const path = new URL(input.url).pathname
    const id = input.headers.get('X-MoneyRedux-Book')
    fake.requests.push([`${input.method} ${path}`, id])
    if (path === '/api/books' && input.method === 'POST') {
      fake.making = 'n'
      if (fake.oneAtATime) fake.books.forEach((b) => (b.state = 'CLOSED'))
      return answer(201, { id: 'n' })
    }
    if (path === '/api/books') {
      const { books, current, oneAtATime, codeNeeded } = fake
      return answer(200, { books, current, oneAtATime, codeNeeded })
    }
    if (path === '/api/books/code' && input.method === 'POST') {
      fake.codeNeeded = false
      return answer(200, {
        books: fake.books,
        current: fake.current,
        oneAtATime: fake.oneAtATime,
        codeNeeded: false,
      })
    }
    const [, target, action] = /^\/api\/books\/(.+)\/(open|close|cancel)$/.exec(path) ?? []
    if (action === 'cancel') {
      fake.making = null
      return answer(204, null)
    }
    if (action === 'open') {
      fake.books.forEach((b) => (b.state = b.id === target ? 'OPEN' : 'CLOSED'))
      fake.current = target!
      return answer(200, stateOf(target!))
    }
    if (action === 'close') {
      if (fake.closeRefused) return error(409, 'BOOK_BUSY')
      if (fake.oneAtATime) fake.books.find((b) => b.id === target)!.state = 'CLOSED'
      fake.current = null
      return answer(200, stateOf(target!))
    }
    const known = [...fake.books.map((b) => b.id), ...(fake.making ? [fake.making] : [])]
    if (id === null && known.length !== 1) return error(400, 'BOOK_NOT_NAMED')
    const named = id ?? known[0]!
    if (!known.includes(named)) return error(404, 'NOT_FOUND')
    if (path === '/api/book/state') return answer(200, stateOf(named))
    if (path === '/api/book/new') {
      return answer(200, { baseCurrencies: ['AUD'], defaultBaseCurrency: 'AUD' })
    }
    if (path === '/api/currencies') {
      return answer(200, { currencies: [{ code: 'AUD', minorUnits: 2 }] })
    }
    if (path === '/api/accounts') {
      return answer(200, { groups: [], accounts: [], canary: `CANARY_DATA_OF_${named}` })
    }
    return answer(200, {})
  }) as typeof fetch
  return fake
})

class FakeSocket {
  static all: FakeSocket[] = []
  onopen: (() => void) | null = null
  onmessage: ((e: { data: string }) => void) | null = null
  onclose: (() => void) | null = null
  url: string
  constructor(url: string) {
    this.url = url
    FakeSocket.all.push(this)
  }
  close() {}
  static get query() {
    return new URL(FakeSocket.all.at(-1)!.url).search
  }
}

const TYPED = 'CANARY_TYPED_TEXT'
const FIELD = 'canary field'
const at = (path: string) => `at ${path}`

/** A page with a book's data and a form that holds what is typed until it is saved. */
function Page() {
  const { data } = useQuery({
    queryKey: ['canary-page'],
    queryFn: async () => (await api.GET('/api/accounts')).data as unknown as { canary: string },
  })
  const [text, setText] = useState('')
  useUnsaved(text !== '')
  return (
    <>
      <p>{data?.canary}</p>
      <p>{at(useLocation().pathname)}</p>
      <input aria-label={FIELD} value={text} onChange={(e) => setText(e.target.value)} />
    </>
  )
}

function mount(path = '/canary') {
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={createQueryClient()}>
          <MemoryRouter initialEntries={[path]}>
            <SignInGate>
              <BookGate>
                <FormatSettingsProvider>
                  <Routes>
                    <Route element={<Shell />}>
                      <Route
                        path="accounts/new"
                        element={
                          <AwaitFormatSettings>
                            <AccountScreen />
                          </AwaitFormatSettings>
                        }
                      />
                      <Route path="*" element={<Page />} />
                    </Route>
                  </Routes>
                </FormatSettingsProvider>
              </BookGate>
            </SignInGate>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const book = (id: string, state = 'OPEN', encrypted = false) => ({
  id,
  name: `CANARY_NAME_${id}`,
  state,
  encrypted,
})

/** Standalone has one book open at a time; a server has each of them open. */
function serverWith(oneAtATime: boolean) {
  server.oneAtATime = oneAtATime
  server.books = [book('a'), book('b', oneAtATime ? 'CLOSED' : 'OPEN')]
  server.current = 'a'
}

/** jsdom lays nothing out, so Mantine takes the dropdown's button for out of view and hides it. */
const SHOWN = { hidden: true }

const headerButton = () => screen.findByRole('button', { name: 'Book: CANARY_NAME_a' })

async function choose(item: RegExp) {
  await userEvent.click(await headerButton())
  await userEvent.click(await screen.findByRole('menuitem', { name: item, ...SHOWN }))
}

async function anotherBook() {
  await choose(/Another book/)
  const dialog = await screen.findByRole('dialog', { name: 'Your books' })
  await within(dialog).findByText('CANARY_NAME_b')
  return within(dialog)
}

const listPage = () => screen.findByRole('heading', { name: 'Your books' })

describe('the books menu and the list of books', () => {
  beforeEach(() => {
    sessionStorage.clear()
    localStorage.clear()
    turnToBook(undefined)
    FakeSocket.all = []
    vi.stubGlobal('WebSocket', FakeSocket)
    Object.assign(server, {
      books: [book('a')],
      current: 'a',
      oneAtATime: true,
      codeNeeded: false,
      making: null,
      newBook: false,
      closeRefused: false,
      requests: [],
    })
  })
  afterEach(() => vi.unstubAllGlobals())

  it('asks for the server code when lost book access needs it', async () => {
    server.oneAtATime = false
    server.codeNeeded = true
    turnToBook(null)
    mount('/books')
    expect(await screen.findByText(/list of who may open the books was lost/)).toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('Code from the server'), 'CANARY-CODE')
    await userEvent.click(screen.getByRole('button', { name: 'Use the code' }))
    await waitFor(() => expect(server.codeNeeded).toBe(false))
  })

  it.each([
    ['standalone', true, false, ['Closes it in every window.'], ['Lock now']],
    ['a server, plain book', false, false, ['Only for you.'], ['Lock now', 'every window']],
    ['a server, encrypted book', false, true, ['Only for you.', 'Lock now is different'], []],
  ])(
    'shows the only book at once, and a menu that says what closing does in %s',
    async (_, oneAtATime, encrypted, said, notSaid) => {
      server.oneAtATime = oneAtATime
      server.books = [book('a', 'OPEN', encrypted)]
      mount()
      await screen.findByText('CANARY_DATA_OF_a')

      await userEvent.click(await headerButton())

      const menu = await screen.findByRole('menu', SHOWN)
      expect(menu).toHaveTextContent('CANARY_NAME_a')
      expect(within(menu).getAllByRole('menuitem', SHOWN)).toHaveLength(2)
      expect(
        within(menu).getByRole('menuitem', { name: /Another book/, ...SHOWN }),
      ).toHaveTextContent('Open another, or make a new one.')
      const close = within(menu).getByRole('menuitem', { name: /Close book/, ...SHOWN })
      for (const text of said) expect(close).toHaveTextContent(text)
      for (const text of notSaid) expect(close).not.toHaveTextContent(text)
    },
  )

  it.each([
    ['standalone', true],
    ['server', false],
  ])('closes the book and shows the list, with nothing of the book (%s)', async (_, one) => {
    serverWith(one)
    mount()
    await screen.findByText('CANARY_DATA_OF_a')

    await choose(/Close book/)

    await listPage()
    expect(server.requests).toContainEqual(['POST /api/books/a/close', expect.anything()])
    expect(server.posts()).toEqual(['POST /api/books/a/close'])
    expect(FakeSocket.query).toBe('?book=none')
    expect(screen.queryByText('CANARY_DATA_OF_a')).not.toBeInTheDocument()
    expect(screen.queryByRole('textbox', { name: FIELD })).not.toBeInTheDocument()
  })

  it('says why a book was not closed, and keeps showing it', async () => {
    server.closeRefused = true
    mount()
    await screen.findByText('CANARY_DATA_OF_a')

    await choose(/Close book/)

    const dialog = await screen.findByRole('dialog', { name: 'The book was not closed' })
    expect(dialog).toHaveTextContent('An import or another change to the book is running.')
    expect(screen.getByText('CANARY_DATA_OF_a')).toBeInTheDocument()
  })

  it.each([
    ['standalone', true, /closes the one you have open, in every window/],
    ['server', false, /Only this window changes/],
  ])(
    'lists the books, marking the one shown, and says what opening does (%s)',
    async (_, one, said) => {
      serverWith(one)
      mount()
      await screen.findByText('CANARY_DATA_OF_a')

      const dialog = await anotherBook()

      expect(dialog.getByText(said)).toBeInTheDocument()
      expect(dialog.getByText('Shown now')).toBeInTheDocument()
      expect(dialog.queryByRole('button', { name: 'Open CANARY_NAME_a' })).not.toBeInTheDocument()
      expect(dialog.getByRole('button', { name: 'Open CANARY_NAME_b' })).toBeEnabled()
      expect(dialog.getByRole('button', { name: 'New book' })).toBeEnabled()
    },
  )

  it.each([
    ['standalone, which opens it first', true, ['POST /api/books/b/open']],
    ['a server, which posts nothing', false, []],
  ])('shows the other book from its first page in %s', async (_, one, posts) => {
    serverWith(one)
    mount()
    await screen.findByText('CANARY_DATA_OF_a')
    const dialog = await anotherBook()

    await userEvent.click(dialog.getByRole('button', { name: 'Open CANARY_NAME_b' }))

    await screen.findByText('CANARY_DATA_OF_b')
    expect(await screen.findByText(at('/'))).toBeInTheDocument()
    expect(screen.queryByText('CANARY_DATA_OF_a')).not.toBeInTheDocument()
    expect(screen.getByRole('textbox', { name: FIELD })).toHaveValue('')
    expect(server.posts()).toEqual(posts)
    expect(FakeSocket.query).toBe('?book=b')
  })

  it.each([
    ['closing the book', 'close', 'POST /api/books/a/close'],
    ['opening another', 'open', 'POST /api/books/b/open'],
    ['beginning a new one', 'new', 'POST /api/books'],
  ])('asks before %s loses what is typed', async (_, action, post) => {
    serverWith(true)
    mount()
    await screen.findByText('CANARY_DATA_OF_a')
    const field = screen.getByRole('textbox', { name: FIELD })
    await userEvent.type(field, TYPED)
    const start = async () => {
      if (action === 'close') return choose(/Close book/)
      const dialog = await anotherBook()
      const name = action === 'open' ? 'Open CANARY_NAME_b' : 'New book'
      await userEvent.click(dialog.getByRole('button', { name }))
    }
    const question = () => screen.findByRole('dialog', { name: 'Discard what you have typed?' })

    await start()
    // The dialog's close button has the same name.
    await userEvent.click(within(await question()).getByText('Keep typing'))

    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(field).toHaveValue(TYPED)
    expect(server.posts()).toEqual([])

    await start()
    await userEvent.click(within(await question()).getByRole('button', { name: 'Discard' }))

    await waitFor(() => expect(server.posts()).toEqual([post]))
    await waitFor(() => expect(screen.queryByDisplayValue(TYPED)).not.toBeInTheDocument())
  })

  it('asks before closing the book over a half-filled account form', async () => {
    mount('/accounts/new')
    const name = await screen.findByRole('textbox', { name: /^Name/ })
    await userEvent.type(name, TYPED)

    await choose(/Close book/)

    await screen.findByRole('dialog', { name: 'Discard what you have typed?' })
    expect(name).toHaveValue(TYPED)
    expect(server.posts()).toEqual([])
  })

  it('sets up a new book, which can be given up to return to the list', async () => {
    serverWith(true)
    mount()
    await screen.findByText('CANARY_DATA_OF_a')
    const dialog = await anotherBook()

    await userEvent.click(dialog.getByRole('button', { name: 'New book' }))

    await screen.findByRole('heading', { name: 'Set up your book' })
    expect(screen.queryByText('CANARY_DATA_OF_a')).not.toBeInTheDocument()
    await userEvent.click(await screen.findByRole('button', { name: 'Cancel the new book' }))

    await listPage()
    expect(server.requests).toContainEqual(['POST /api/books/n/cancel', expect.anything()])
    expect(server.posts()).toEqual(['POST /api/books', 'POST /api/books/n/cancel'])
  })

  it('offers no way out of the setup of the very first book', async () => {
    server.books = [{ id: 'a', name: null as unknown as string, state: 'NOT_MADE' }]
    mount()
    await screen.findByRole('heading', { name: 'Set up your book' })
    await waitFor(() => expect(server.requests.map(([w]) => w)).toContain('GET /api/books'))

    expect(screen.queryByRole('button', { name: 'Cancel the new book' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Your books' })).not.toBeInTheDocument()
  })

  it('names a locked book, and goes to the list without closing anything', async () => {
    server.books = [book('a', 'LOCKED', true), book('b', 'CLOSED')]
    mount()
    expect(await screen.findByText('CANARY_NAME_a')).toBeInTheDocument()

    await userEvent.click(screen.getByRole('button', { name: 'Your books' }))

    await listPage()
    expect(server.posts()).toEqual([])
  })

  it('says that the name of a new book is not encrypted', async () => {
    server.newBook = true
    mount()
    expect(await screen.findByText(/name is not encrypted/)).toBeInTheDocument()
  })

  it('says of each book in the list that it is locked, damaged or without its file', async () => {
    server.current = null
    server.books = [book('a', 'LOCKED'), book('b', 'DAMAGED'), book('c', 'MISSING')]
    mount()
    await listPage()

    for (const [name, state] of [
      ['CANARY_NAME_a', 'Locked'],
      ['CANARY_NAME_b', 'Damaged'],
      ['CANARY_NAME_c', 'Its file is missing'],
    ]) {
      const row = (await screen.findByText(name!)).closest('li')!
      expect(within(row).getByText(state!)).toBeInTheDocument()
    }
  })
})
