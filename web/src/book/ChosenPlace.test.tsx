import { MantineProvider } from '@mantine/core'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClientProvider } from '@tanstack/react-query'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { createQueryClient } from '../api/queryClient'
import { shownBook, turnToBook } from '../api/whichBook'
import { createI18n } from '../i18n'
import { BookGate } from './BookGate'

/** A standalone app with its books, and what the user does in the system's dialog. */
const app = vi.hoisted(() => {
  type Book = { id: string; name: string | null; state: string; folder?: string | null }
  const fake = {
    books: [] as Book[],
    newBookFolder: null as string | null,
    choice: { state: 'CHOSEN' } as { state: string; folder?: string; risk?: string | null },
    /** How often the dialog is still open when asked. */
    asking: 0,
    /** The app's answer that it shows the dialog waits for this. */
    held: undefined as Promise<void> | undefined,
    /** The code each of these requests is refused with, as `METHOD path`, one after the other. */
    refuse: {} as Record<string, string[]>,
    /** Each request but the reads, as `METHOD path`, with its body. */
    sent: [] as [string, unknown][],
  }
  const answer = (status: number, body: unknown) =>
    new Response(status === 204 ? null : JSON.stringify(body), {
      status,
      headers: { 'Content-Type': 'application/json' },
    })
  const NativeRequest = globalThis.Request
  // Node has no page for a relative address to be of.
  globalThis.Request = class extends NativeRequest {
    constructor(input: string | URL | Request, init?: RequestInit) {
      super(typeof input === 'string' ? new URL(input, 'http://canary.local') : input, init)
    }
  } as typeof Request
  const open = (id: string, state: string) => {
    fake.books.forEach((b) => (b.state = b.state === 'OPEN' ? 'CLOSED' : b.state))
    const known = fake.books.find((b) => b.id === id)
    if (known) known.state = state
    else fake.books.push({ id, name: 'CANARY_OPENED', state })
    return answer(200, { id })
  }
  globalThis.fetch = (async (input: Request | string) => {
    if (typeof input === 'string') return answer(200, {})
    const path = new URL(input.url).pathname
    const what = `${input.method} ${path}`
    if (input.method !== 'GET') {
      fake.sent.push([what, await input.text().then((t) => t && (JSON.parse(t) as unknown))])
    }
    const code = fake.refuse[what]?.shift()
    if (code) return answer(409, { code, params: {} })
    if (path === '/api/books') {
      const { books, newBookFolder } = fake
      const listed = books.filter((b) => b.id !== 'new')
      return answer(200, { books: listed, current: null, oneAtATime: true, newBookFolder })
    }
    if (what === 'POST /api/file-choices') {
      await fake.held
      return answer(201, { id: 'choice', state: 'ASKING' })
    }
    if (path === '/api/file-choices/choice') {
      return answer(200, {
        id: 'choice',
        ...(fake.asking-- > 0 ? { state: 'ASKING' } : fake.choice),
      })
    }
    if (path === '/api/file-choices/choice/cancel') return answer(204, null)
    if (path === '/api/books/from-file') return open('found', 'OPEN')
    if (path === '/api/books/in-folder') return open('new', 'NOT_MADE')
    if (path === '/api/books/b/found') return open('b', 'OPEN')
    if (path === '/api/book/state') {
      const id = input.headers.get('X-MoneyRedux-Book')
      const book = fake.books.find((b) => b.id === id)
      const state = { OPEN: 'UNLOCKED', NOT_MADE: 'NO_BOOK', MISSING: 'NO_BOOK' }[book?.state ?? '']
      return answer(200, { id, state: state ?? 'CLOSED', secretsAllowed: true })
    }
    return answer(200, {})
  }) as typeof fetch
  return fake
})

class FakeSocket {
  close() {}
}

const FOLDER = '/home/canary/Books'
const APP = 'CANARY_APP'

/** The window, showing this book, or the list. */
function mount(shown: string | null = null) {
  turnToBook(shown)
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={createQueryClient()}>
          <MemoryRouter>
            <BookGate>
              <p>{APP}</p>
            </BookGate>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const click = async (name: string | RegExp) =>
  userEvent.click(await screen.findByRole('button', { name }))
const sent = (what: string) => app.sent.filter(([w]) => w === what).map(([, body]) => body)

describe('choosing a book or a folder on this computer', () => {
  beforeEach(() => {
    sessionStorage.clear()
    vi.stubGlobal('WebSocket', FakeSocket)
    Object.assign(app, {
      books: [
        { id: 'a', name: 'CANARY_A', state: 'CLOSED', folder: null },
        { id: 'b', name: 'CANARY_B', state: 'MISSING', folder: FOLDER },
      ],
      newBookFolder: null,
      choice: { state: 'CHOSEN', folder: FOLDER, risk: null },
      asking: 0,
      held: undefined,
      refuse: {},
      sent: [],
    })
  })
  afterEach(() => vi.unstubAllGlobals())

  it('opens a book file once the user has chosen it, and shows the book', async () => {
    app.asking = 1
    mount()
    await click('Open a book file…')
    expect(await screen.findByText(/in the window that has opened/)).toBeInTheDocument()

    await screen.findByText(APP, undefined, { timeout: 3000 })

    expect(sent('POST /api/file-choices')).toEqual([{ kind: 'BOOK' }])
    expect(sent('POST /api/books/from-file')).toEqual([{ choice: 'choice' }])
    expect(shownBook()).toBe('found')
  })

  it('closes the dialog and changes nothing when the user cancels in the system’s, or here', async () => {
    app.choice = { state: 'CANCELLED' }
    mount()
    await click('Open a book file…')
    await screen.findByRole('dialog')
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument(), {
      timeout: 3000,
    })

    app.asking = 1000
    await click('Open a book file…')
    await screen.findByRole('dialog')
    await waitFor(() => expect(sent('POST /api/file-choices')).toHaveLength(2))
    await click('Stop choosing')

    await waitFor(() => expect(sent('POST /api/file-choices/choice/cancel')).toHaveLength(1))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(sent('POST /api/books/from-file')).toEqual([])
  })

  it('closes the dialog also when the user stops before the app has said that it is open', async () => {
    app.asking = 1000
    let answer = () => {}
    app.held = new Promise<void>((resolve) => (answer = resolve))
    mount()
    await click('Open a book file…')
    await click('Stop choosing')
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(sent('POST /api/file-choices/choice/cancel')).toEqual([])

    answer()

    await waitFor(() => expect(sent('POST /api/file-choices/choice/cancel')).toHaveLength(1))
    expect(sent('POST /api/books/from-file')).toEqual([])
  })

  it('closes the dialog when the screen that asked is left', async () => {
    app.asking = 1000
    const { unmount } = mount()
    await click('Open a book file…')
    await waitFor(() => expect(sent('POST /api/file-choices')).toHaveLength(1))

    unmount()

    await waitFor(() => expect(sent('POST /api/file-choices/choice/cancel')).toHaveLength(1))
  })

  it.each([
    ['NETWORK', /network drive/],
    ['SYNCED', /cloud service/],
  ])('warns of a folder at risk (%s), and lets the user go on', async (risk, text) => {
    app.choice = { state: 'CHOSEN', folder: FOLDER, risk }
    mount()
    await click('Open a book file…')

    const dialog = await screen.findByRole(
      'dialog',
      { name: 'Keep a book there?' },
      { timeout: 3000 },
    )
    expect(within(dialog).getByText(text)).toBeInTheDocument()
    expect(within(dialog).getByText(`Folder: ${FOLDER}`)).toBeInTheDocument()
    expect(sent('POST /api/books/from-file')).toEqual([])
    await click('Use it anyway')

    await screen.findByText(APP)
    expect(sent('POST /api/books/from-file')).toEqual([{ choice: 'choice' }])
  })

  it('says why a file is refused, and lets the user choose another', async () => {
    app.refuse = { 'POST /api/books/from-file': ['BOOK_FILE_NOT_A_BOOK'] }
    mount()
    await click('Open a book file…')
    expect(await screen.findByRole('alert', undefined, { timeout: 3000 })).toHaveTextContent(
      'not a book made with this app',
    )
    await click('Choose another')

    await screen.findByText(APP, undefined, { timeout: 3000 })
    expect(sent('POST /api/file-choices')).toHaveLength(2)
  })

  it('tries a book again that another app had open, without choosing it again', async () => {
    app.refuse = { 'POST /api/books/from-file': ['BOOK_FILE_IN_USE'] }
    mount()
    await click('Open a book file…')
    expect(await screen.findByRole('alert', undefined, { timeout: 3000 })).toHaveTextContent(
      'Another app has this book open',
    )
    await click('Try again')

    await screen.findByText(APP)
    expect(sent('POST /api/file-choices')).toHaveLength(1)
  })

  it('opens a book without its key file only once the user says they have the recovery key', async () => {
    app.refuse = { 'POST /api/books/from-file': ['BOOK_FILE_NO_KEYS'] }
    mount()
    await click('Open a book file…')
    await screen.findByText(/without its key file/, undefined, { timeout: 3000 })
    await click('I have the recovery key')

    await screen.findByText(APP)
    expect(sent('POST /api/books/from-file')).toEqual([
      { choice: 'choice' },
      { choice: 'choice', withoutKeyFile: true },
    ])
  })

  it('says so when the system’s dialog cannot be shown', async () => {
    app.choice = { state: 'FAILED' }
    mount()
    await click('Open a book file…')
    expect(await screen.findByRole('alert', undefined, { timeout: 3000 })).toHaveTextContent(
      'could not be shown',
    )
    app.choice = { state: 'CHOSEN' }
    await click('Try again')
    await screen.findByText(APP)
  })

  it('shows where a missing book was, and finds it', async () => {
    mount()
    const row = (await screen.findByText('CANARY_B')).closest('li')!
    expect(within(row).getByText('Its file is missing')).toBeInTheDocument()
    expect(within(row).getByText(FOLDER)).toBeInTheDocument()
    expect(within(row).queryByRole('button', { name: 'Open CANARY_B' })).not.toBeInTheDocument()

    await click('Find CANARY_B')

    await screen.findByText(APP, undefined, { timeout: 3000 })
    expect(sent('POST /api/books/b/found')).toEqual([{ choice: 'choice' }])
    expect(shownBook()).toBe('b')
  })

  it('says where a new book in place of a missing one will be', async () => {
    app.books = [{ id: 'b', name: 'CANARY_B', state: 'MISSING', folder: FOLDER }]
    mount('b')

    expect(await screen.findByText(`Your new book will be kept in ${FOLDER}`)).toBeInTheDocument()
  })

  it('closes the dialog when the app cannot say what was chosen, and can ask again', async () => {
    app.asking = 1
    app.refuse = { 'GET /api/file-choices/choice': ['INTERNAL_ERROR'] }
    mount()
    await click('Open a book file…')
    await screen.findByRole('alert', undefined, { timeout: 3000 })
    expect(sent('POST /api/file-choices/choice/cancel')).toHaveLength(1)

    app.asking = 0
    await click('Try again')

    await screen.findByText(APP, undefined, { timeout: 3000 })
  })

  it('keeps a new book in the folder chosen at setup, and says where', async () => {
    app.books = [{ id: 'first', name: null, state: 'NOT_MADE' }]
    mount('first')
    expect(await screen.findByText(/kept in the app's own folder/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Open a book file…' })).toBeInTheDocument()
    app.newBookFolder = `${FOLDER}/Money Redux`

    await click('Keep it in another folder…')

    expect(
      await screen.findByText(`Your new book will be kept in ${FOLDER}/Money Redux`, undefined, {
        timeout: 3000,
      }),
    ).toBeInTheDocument()
    expect(sent('POST /api/file-choices')).toEqual([{ kind: 'FOLDER' }])
    expect(sent('POST /api/books/in-folder')).toEqual([{ choice: 'choice' }])
    expect(shownBook()).toBe('new')
  })

  it('offers to find the book at setup when its file is gone', async () => {
    app.books = [{ id: 'b', name: 'CANARY_B', state: 'MISSING' }]
    mount('b')
    await click('Find my book…')

    await screen.findByText(APP, undefined, { timeout: 3000 })
    expect(sent('POST /api/books/b/found')).toHaveLength(1)
  })
})
