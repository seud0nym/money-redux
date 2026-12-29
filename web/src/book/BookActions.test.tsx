import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter, useLocation } from 'react-router-dom'
import { createQueryClient } from '../api/queryClient'
import { forgetShownBook, shownBook, turnToBook } from '../api/whichBook'
import { createI18n } from '../i18n'
import { BookGate } from './BookGate'
import { BookSettings } from './BookActions'
import { BookMenu } from './BookMenu'
import { setDeletionPending } from './useBook'

/** The books, as the requests of the typed client reach them. */
const server = vi.hoisted(() => {
  type Book = { id: string; name: string | null; state: string }
  const fake = {
    books: [] as Book[],
    oneAtATime: true,
    passwordNeeded: false,
    secretsAllowed: true,
    setAside: 0,
    /** The code each of these requests is refused with, as `METHOD path`. */
    refuse: {} as Record<string, string>,
    /** Each request but the reads, as `METHOD path`, with its body. */
    sent: [] as [string, unknown][],
    /** How often the list of books has been read. */
    listed: 0,
    /** Held back until it resolves: the answers of these requests. */
    held: new Map<string, Promise<void>>(),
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
  globalThis.fetch = (async (input: Request | string) => {
    if (typeof input === 'string') return answer(200, {})
    const path = new URL(input.url).pathname
    const what = `${input.method} ${path}`
    const body: unknown =
      input.method === 'GET' ? undefined : await input.text().then((t) => t && JSON.parse(t))
    if (input.method !== 'GET') fake.sent.push([what, body])
    await fake.held.get(what)
    const code = fake.refuse[what]
    const [, id, action] = /^\/api\/books\/([^/]+)\/(\w+)$/.exec(path) ?? []
    const off = () => (fake.books = fake.books.filter((b) => b.id !== id))
    if (code) {
      // The book is off the list by then.
      if (code === 'BOOK_DELETE_PENDING') off()
      return answer(code === 'BOOK_DELETE_PENDING' ? 500 : 409, { code, params: {} })
    }
    if (path === '/api/books') {
      fake.listed++
      const { books, oneAtATime } = fake
      return answer(200, { books, current: null, oneAtATime })
    }
    if (action === 'deletion') {
      const { passwordNeeded, setAside, secretsAllowed } = fake
      return answer(200, { passwordNeeded, setAside, secretsAllowed })
    }
    if (action === 'delete' || action === 'forget') {
      off()
      return answer(204, null)
    }
    const shown = input.headers.get('X-MoneyRedux-Book') ?? 'a'
    if (path === '/api/book/name') {
      fake.books.find((b) => b.id === shown)!.name = (body as { name: string }).name
      return answer(204, null)
    }
    if (path === '/api/book/state') {
      return answer(200, {
        id: shown,
        state: 'UNLOCKED',
        encrypted: false,
        secretsAllowed: true,
        signedIn: !fake.oneAtATime,
      })
    }
    return answer(200, {})
  }) as typeof fetch
  return fake
})

class FakeSocket {
  close() {}
}

const at = (path: string) => `at ${path}`

function Page() {
  const { pathname, hash } = useLocation()
  return (
    <>
      <p>{at(pathname + hash)}</p>
      <BookMenu />
      <BookSettings />
    </>
  )
}

function mount() {
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={createQueryClient()}>
          <MemoryRouter initialEntries={['/canary']}>
            <BookGate>
              <Page />
            </BookGate>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const NAME = 'CANARY_NAME_a'
const OTHER = 'CANARY_NAME_b'
/** jsdom lays nothing out, so Mantine takes a dropdown for out of view and hides it. */
const SHOWN = { hidden: true }

const settings = async () =>
  within((await screen.findByRole('heading', { name: 'This book' })).parentElement!)

async function fromSettings(button: string) {
  await userEvent.click((await settings()).getByRole('button', { name: button }))
  return within(await screen.findByRole('dialog'))
}

async function yourBooks() {
  await userEvent.click(await screen.findByRole('button', { name: `Book: ${NAME}` }))
  await userEvent.click(await screen.findByRole('menuitem', { name: /Another book/, ...SHOWN }))
  const dialog = within(await screen.findByRole('dialog', { name: 'Your books' }))
  await dialog.findByText(OTHER)
  return dialog
}

async function rowMenu(list: ReturnType<typeof within>, name: string) {
  await userEvent.click(list.getByRole('button', { name: `Rename or delete ${name}` }))
  // The menu that holds this book's actions: the header's can still be on its way out.
  const item = await screen.findByRole('menuitem', { name: 'Delete book', ...SHOWN })
  return within(item.closest<HTMLElement>('[role="menu"]')!)
}

async function fromList(name: string, item: string) {
  const menu = await rowMenu(await yourBooks(), name)
  await userEvent.click(menu.getByRole('menuitem', { name: item, ...SHOWN }))
  const title = item === 'Delete book' ? `Delete ${name}?` : `Remove ${name} from the list?`
  return within(await screen.findByRole('dialog', { name: title }))
}

const submit = (dialog: ReturnType<typeof within>, name: string) =>
  dialog.getByRole('button', { name })

const typeName = async (dialog: ReturnType<typeof within>, typed: string) =>
  userEvent.type(await dialog.findByLabelText(/^Type the book's name/), typed)

describe('renaming and deleting a book', () => {
  beforeEach(() => {
    sessionStorage.clear()
    turnToBook('a')
    setDeletionPending(false)
    vi.stubGlobal('WebSocket', FakeSocket)
    Object.assign(server, {
      books: [
        { id: 'a', name: NAME, state: 'OPEN' },
        { id: 'b', name: OTHER, state: 'CLOSED' },
      ],
      oneAtATime: true,
      passwordNeeded: false,
      secretsAllowed: true,
      setAside: 0,
      refuse: {},
      sent: [],
      held: new Map(),
    })
  })
  afterEach(() => vi.unstubAllGlobals())

  it('renames the open book, and says that names are not encrypted', async () => {
    mount()
    const dialog = await fromSettings('Rename')
    expect(dialog.getByText(/Book names are not encrypted/)).toBeInTheDocument()

    const field = dialog.getByLabelText('Name')
    await userEvent.clear(field)
    expect(submit(dialog, 'Rename')).toBeDisabled()
    await userEvent.type(field, 'CANARY_NEW_NAME')
    await userEvent.click(submit(dialog, 'Rename'))

    expect(await screen.findByRole('button', { name: 'Book: CANARY_NEW_NAME' })).toBeInTheDocument()
    expect(server.sent).toEqual([['PUT /api/book/name', { name: 'CANARY_NEW_NAME' }]])
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('says why a book was not renamed', async () => {
    server.refuse['PUT /api/book/name'] = 'BOOK_LOCKED'
    mount()
    const dialog = await fromSettings('Rename')

    await userEvent.click(submit(dialog, 'Rename'))

    expect(await dialog.findByRole('alert')).toHaveTextContent('The book is locked.')
  })

  it('offers renaming in the list for the open book only', async () => {
    mount()
    const list = await yourBooks()

    let menu = await rowMenu(list, OTHER)
    expect(menu.queryByRole('menuitem', { name: 'Rename', ...SHOWN })).not.toBeInTheDocument()
    await userEvent.keyboard('{Escape}')
    await waitFor(() => expect(screen.queryByRole('menu', SHOWN)).not.toBeInTheDocument())
    if (!screen.queryByRole('dialog', { name: 'Your books' })) await yourBooks()

    menu = await rowMenu(within(screen.getByRole('dialog', { name: 'Your books' })), NAME)
    expect(menu.getByRole('menuitem', { name: 'Rename', ...SHOWN })).toBeInTheDocument()
  })

  it('deletes only after the name is typed, and then shows the list', async () => {
    server.setAside = 2
    mount()
    const dialog = await fromSettings('Delete book')

    expect(await dialog.findByText(/deleted for good/)).toBeInTheDocument()
    expect(dialog.getByText(/Backups of the book stay/)).toBeInTheDocument()
    expect(dialog.getByText('2 books that a restore set aside stay.')).toBeInTheDocument()
    expect(dialog.getByText(/may be recoverable from the disk/)).toBeInTheDocument()
    expect(dialog.queryByLabelText(/password/)).not.toBeInTheDocument()
    expect(submit(dialog, 'Delete for good')).toBeDisabled()
    await typeName(dialog, 'CANARY_NAME')
    expect(submit(dialog, 'Delete for good')).toBeDisabled()
    await typeName(dialog, '_a')
    await userEvent.click(submit(dialog, 'Delete for good'))

    expect(await screen.findByRole('heading', { name: 'Your books' })).toBeInTheDocument()
    expect(server.sent).toEqual([['POST /api/books/a/delete', { name: NAME }]])
    expect(shownBook()).toBeNull()
    expect(screen.queryByText(NAME)).not.toBeInTheDocument()
  })

  it.each([
    ['standalone', true, "The book's password"],
    ['a server', false, /or your sign-in password/],
  ])('asks for the password of an encrypted book (%s)', async (_, oneAtATime, label) => {
    server.oneAtATime = oneAtATime
    server.passwordNeeded = true
    mount()
    const dialog = await fromSettings('Delete book')

    await typeName(dialog, NAME)
    expect(dialog.queryByText(/recoverable/)).not.toBeInTheDocument()
    expect(submit(dialog, 'Delete for good')).toBeDisabled()
    await userEvent.type(dialog.getByLabelText(label), 'CANARY_PASSWORD')
    await userEvent.click(submit(dialog, 'Delete for good'))

    await waitFor(() =>
      expect(server.sent).toEqual([
        ['POST /api/books/a/delete', { name: NAME, password: 'CANARY_PASSWORD' }],
      ]),
    )
  })

  it('deletes another book from the list, and keeps showing the open one', async () => {
    mount()
    const dialog = await fromList(OTHER, 'Delete book')

    expect(await dialog.findByText(/There are no books set aside/)).toBeInTheDocument()
    await typeName(dialog, OTHER)
    await userEvent.click(submit(dialog, 'Delete for good'))

    await waitFor(() => expect(screen.queryByText(OTHER)).not.toBeInTheDocument())
    expect(shownBook()).toBe('a')
    expect(screen.getByText('at /canary')).toBeInTheDocument()
  })

  it.each([
    ['BOOK_NAME_WRONG', 'That is not the name of the book.'],
    ['UNLOCK_FAILED', "That is not the book's password or recovery key."],
    ['BOOK_BUSY', 'An import or another change to the book is running.'],
  ])('says why a book was not deleted (%s)', async (code, said) => {
    server.refuse['POST /api/books/a/delete'] = code
    server.passwordNeeded = true
    mount()
    const dialog = await fromSettings('Delete book')

    await typeName(dialog, NAME)
    await userEvent.type(dialog.getByLabelText("The book's password"), 'CANARY_PASSWORD')
    await userEvent.click(submit(dialog, 'Delete for good'))

    expect(await dialog.findByRole('alert')).toHaveTextContent(said)
    expect(dialog.getByLabelText("The book's password")).toHaveValue('')
    expect(shownBook()).toBe('a')
  })

  it('says so when the book cannot be checked, and offers no deletion', async () => {
    server.refuse['GET /api/books/a/deletion'] = 'BOOK_IS_LINK'
    mount()
    const dialog = await fromSettings('Delete book')

    expect(await dialog.findByRole('alert')).toHaveTextContent('is a link to a file')
    expect(submit(dialog, 'Delete for good')).toBeDisabled()
  })

  it('still says that files were left, on the list the window turns to', async () => {
    server.refuse['POST /api/books/a/delete'] = 'BOOK_DELETE_PENDING'
    mount()
    const dialog = await fromSettings('Delete book')

    await typeName(dialog, NAME)
    await userEvent.click(submit(dialog, 'Delete for good'))

    expect(await screen.findByRole('heading', { name: 'Your books' })).toBeInTheDocument()
    expect(screen.getByRole('alert')).toHaveTextContent('some of its files could not be deleted')
    await userEvent.click(screen.getByRole('button', { name: 'Dismiss' }))
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it.each([
    ['all went', undefined, 0],
    ['files were left', 'BOOK_DELETE_PENDING', 1],
  ])(
    'hears how a deletion went after the window has turned by itself (%s)',
    async (_, code, warnings) => {
      const what = 'POST /api/books/a/delete'
      if (code) server.refuse[what] = code
      let release = () => {}
      server.held.set(what, new Promise<void>((resolve) => (release = resolve)))
      mount()
      const dialog = await fromSettings('Delete book')
      await typeName(dialog, NAME)
      await userEvent.click(submit(dialog, 'Delete for good'))
      await waitFor(() => expect(server.sent).toHaveLength(1))

      // As when the server has closed the book's windows, and this one finds no book to show.
      act(() => turnToBook(null))
      release()

      await screen.findByRole('heading', { name: 'Your books' })
      await waitFor(() => expect(screen.queryAllByRole('alert')).toHaveLength(warnings))
    },
  )

  it('leaves the next sign-in alone when the answer comes after the session has ended', async () => {
    const what = 'POST /api/books/a/delete'
    let release = () => {}
    server.held.set(what, new Promise<void>((resolve) => (release = resolve)))
    mount()
    const dialog = await fromSettings('Delete book')
    await typeName(dialog, NAME)
    await userEvent.click(submit(dialog, 'Delete for good'))
    await waitFor(() => expect(server.sent).toHaveLength(1))

    act(() => forgetShownBook())
    const read = server.listed
    release()

    // The list is read again once the answer has been dealt with.
    await waitFor(() => expect(server.listed).toBeGreaterThan(read))
    expect(shownBook()).toBeUndefined()
  })

  it('asks for the password of a book encrypted since the dialog asked', async () => {
    server.refuse['POST /api/books/a/delete'] = 'BOOK_PASSWORD_NEEDED'
    mount()
    const dialog = await fromSettings('Delete book')
    await typeName(dialog, NAME)
    server.passwordNeeded = true

    await userEvent.click(submit(dialog, 'Delete for good'))

    expect(await dialog.findByLabelText("The book's password")).toBeInTheDocument()
  })

  it('asks for the name the book has now, if it was renamed meanwhile', async () => {
    server.refuse['POST /api/books/a/delete'] = 'BOOK_NAME_WRONG'
    mount()
    const dialog = await fromSettings('Delete book')
    await typeName(dialog, NAME)
    server.books[0] = { id: 'a', name: 'CANARY_RENAMED', state: 'OPEN' }

    await userEvent.click(submit(dialog, 'Delete for good'))

    const field = await dialog.findByLabelText(/CANARY_RENAMED/)
    expect(submit(dialog, 'Delete for good')).toBeDisabled()
    await userEvent.clear(field)
    await userEvent.type(field, 'CANARY_RENAMED')
    expect(submit(dialog, 'Delete for good')).toBeEnabled()
  })

  it('takes a name of 100 characters as the server counts them', async () => {
    mount()
    const dialog = await fromSettings('Rename')
    const field = dialog.getByLabelText('Name')

    fireEvent.change(field, { target: { value: '\u{1F4B0}'.repeat(101) } })

    expect(field).toHaveValue('\u{1F4B0}'.repeat(100))
  })

  it('says that the last book is gone, without telling of sharing', async () => {
    server.books = [server.books[0]]
    mount()
    const dialog = await fromSettings('Delete book')

    await typeName(dialog, NAME)
    await userEvent.click(submit(dialog, 'Delete for good'))

    expect(await screen.findByText(/There is no book in the list/)).toBeInTheDocument()
  })

  it('leads from a shared book to its people', async () => {
    server.oneAtATime = false
    server.refuse['GET /api/books/a/deletion'] = 'BOOK_SHARED'
    mount()
    const dialog = await fromSettings('Delete book')

    expect(await dialog.findByRole('alert')).toHaveTextContent('Someone else can open this book')
    expect(submit(dialog, 'Delete for good')).toBeDisabled()
    await userEvent.click(dialog.getByRole('button', { name: 'See who can open it' }))

    expect(await screen.findByText('at /settings#people')).toBeInTheDocument()
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('shows another shared book first, to get to its people', async () => {
    server.oneAtATime = false
    server.books[1].state = 'OPEN'
    server.refuse['GET /api/books/b/deletion'] = 'BOOK_SHARED'
    mount()
    const dialog = await fromList(OTHER, 'Delete book')

    await userEvent.click(await dialog.findByRole('button', { name: 'See who can open it' }))

    expect(await screen.findByText('at /settings#people')).toBeInTheDocument()
    expect(shownBook()).toBe('b')
  })

  it('asks for no password over a connection that may not carry one', async () => {
    server.oneAtATime = false
    server.passwordNeeded = true
    server.secretsAllowed = false
    mount()
    const dialog = await fromSettings('Delete book')

    expect(await dialog.findByTestId('secrets-blocked')).toBeInTheDocument()
    expect(dialog.queryByLabelText(/password/)).not.toBeInTheDocument()
    expect(submit(dialog, 'Delete for good')).toBeDisabled()
  })

  it('takes a book off the list, and says that its files stay', async () => {
    mount()
    const dialog = await fromSettings('Remove from list')
    expect(dialog.getByText(/Its files stay where they are/)).toBeInTheDocument()

    await userEvent.click(submit(dialog, 'Remove from list'))

    expect(await screen.findByRole('heading', { name: 'Your books' })).toBeInTheDocument()
    expect(server.sent.map(([what]) => what)).toEqual(['POST /api/books/a/forget'])
    expect(screen.queryByText(NAME)).not.toBeInTheDocument()
  })

  it('says why a book was not taken off the list', async () => {
    server.refuse['POST /api/books/b/forget'] = 'BOOK_BUSY'
    mount()
    const dialog = await fromList(OTHER, 'Remove from list')

    await userEvent.click(submit(dialog, 'Remove from list'))

    expect(await dialog.findByRole('alert')).toHaveTextContent('change to the book is running')
  })

  it('offers no removal from the list on a server', async () => {
    server.oneAtATime = false
    mount()
    const list = await settings()
    expect(list.queryByRole('button', { name: 'Remove from list' })).not.toBeInTheDocument()

    const menu = await rowMenu(await yourBooks(), OTHER)
    expect(menu.queryByRole('menuitem', { name: 'Remove from list', ...SHOWN })).toBeNull()
  })
})
