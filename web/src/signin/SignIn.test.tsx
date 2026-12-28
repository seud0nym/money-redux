import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { markUnauthorized, resetUnauthorized } from '../api/session'
import { turnToBook } from '../api/whichBook'
import { App } from '../app/App'
import { applyBookStatus } from '../book/useBook'
import { createI18n } from '../i18n'
import { FormatSettingsProvider, useFormatSettings } from '../settings/FormatSettings'
import { useSaveSettings } from '../settings/useSettings'
import { SignInGate } from './SignInGate'

// Synthetic values only.
const NAME = 'CANARY_Name'
const PASSWORD = 'CANARY_PASSWORD_71fd'
const CODE = 'CANAR-YC0DE-00000-00001'

type Body = Record<string, unknown>
const server = vi.hoisted(() => ({
  signIn: undefined as unknown,
  signInError: undefined as unknown,
  signedIn: true as boolean | undefined,
  secretsAllowed: true,
  bookState: 'UNLOCKED',
  users: [] as { id: string; name: string; self: boolean }[],
  post: vi.fn(),
  put: vi.fn(),
  settings: {},
  bookUnlock: false,
  encrypted: true,
  oidc: false,
  unsynced: false,
  hasSignInPassword: true,
  currentBookId: 'b-1',
  bookPeople: {
    people: [{ id: 'u-1', name: 'CANARY_Name', self: true, oidc: false }],
    others: [{ id: 'u-2', name: 'CANARY_Other', self: false, oidc: false }],
  } as { people: unknown[]; others: unknown[] },
}))
const leaveFor = vi.hoisted(() => vi.fn())
vi.mock('./leaveFor', () => ({ leaveFor }))

vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string) => {
      if (path === '/api/sign-in') return { data: server.signIn, error: server.signInError }
      if (path === '/api/settings') return { data: server.settings }
      if (path === '/api/books')
        return {
          data: {
            books: [{ id: 'b-1', name: 'CANARY_Book', state: 'OPEN' }],
            current: 'b-1',
            oneAtATime: false,
            codeNeeded: false,
          },
        }
      if (path.includes('/api/books/') && path.endsWith('/people'))
        return { data: server.bookPeople }
      if (path === '/api/users/book-unlock') return { data: { on: server.bookUnlock } }
      if (path === '/api/users')
        return { data: { users: server.users, oidc: server.oidc, unsynced: server.unsynced } }
      if (path === '/api/book/state')
        return {
          data: {
            id: 'b-1',
            state: server.bookState,
            encrypted: server.encrypted,
            secretsAllowed: server.secretsAllowed,
            signedIn: server.signedIn,
            hasSignInPassword: server.hasSignInPassword,
          },
        }
      if (path === '/api/accounts') return { data: { groups: [], accounts: [] } }
      if (path === '/api/currencies')
        return { data: (await import('../test/currencies')).TEST_CURRENCIES }
      return { data: undefined, error: { code: 'NOT_FOUND', params: {} } }
    }),
    POST: (path: string, init?: { body: Body }) => server.post(path, init?.body),
    PUT: () => server.put(),
  },
}))

function renderApp(path = '/accounts') {
  const client = createQueryClient()
  render(
    <I18nextProvider i18n={createI18n('en')}>
      <QueryClientProvider client={client}>
        <MemoryRouter initialEntries={[path]}>
          <App />
        </MemoryRouter>
      </QueryClientProvider>
    </I18nextProvider>,
  )
  return client
}

const signedOut = {
  signedIn: false,
  firstAccountNeeded: false,
  secretsAllowed: true,
  oidc: false,
}
const refuse = (code: string) => ({ error: { code, params: {} } })

beforeEach(() => {
  turnToBook('b-1')
  server.signIn = signedOut
  server.signInError = undefined
  server.signedIn = true
  server.secretsAllowed = true
  server.bookState = 'UNLOCKED'
  server.bookUnlock = false
  server.encrypted = true
  server.oidc = false
  server.unsynced = false
  server.hasSignInPassword = true
  leaveFor.mockClear()
  server.users = [
    { id: 'u-1', name: NAME, self: true },
    { id: 'u-2', name: 'CANARY_Other', self: false },
  ]
  server.settings = { locale: 'en-AU', fyStartMonth: 7, fyStartDay: 1, firstDayOfWeek: 1 }
  server.post = vi.fn(async () => ({ data: {} }))
  resetUnauthorized()
})

describe('the sign-in gate', () => {
  it('is ready to type the name in', async () => {
    renderApp()
    act(markUnauthorized)
    expect(await screen.findByLabelText('Name')).toHaveFocus()
  })

  it('takes the app away when the session is over, drops what it held, and signs in again', async () => {
    const client = renderApp()
    expect(await screen.findByRole('heading', { name: 'Accounts' })).toBeInTheDocument()
    act(markUnauthorized)
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Accounts' })).not.toBeInTheDocument()
    expect(client.getQueryCache().getAll()).toEqual([])

    await userEvent.type(screen.getByLabelText('Name'), NAME)
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    expect(await screen.findByRole('heading', { name: 'Accounts' })).toBeInTheDocument()
    expect(server.post).toHaveBeenCalledExactlyOnceWith('/api/sign-in', {
      name: NAME,
      password: PASSWORD,
    })
  })

  it("does not let the last person's unfinished save reach the next person's screens", async () => {
    const saved = { locale: 'en-AU', fyStartMonth: 7, fyStartDay: 1, firstDayOfWeek: 1 }
    let answer: (response: unknown) => void = () => {}
    server.put = vi.fn(() => new Promise((resolve) => (answer = resolve)))
    function Probe() {
      const save = useSaveSettings()
      return <button onClick={() => save.mutate(saved)}>{useFormatSettings().locale}</button>
    }
    server.settings = { ...saved, locale: 'fr-FR' }
    render(
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={createQueryClient()}>
          <MantineProvider>
            <SignInGate>
              <FormatSettingsProvider>
                <Probe />
              </FormatSettingsProvider>
            </SignInGate>
          </MantineProvider>
        </QueryClientProvider>
      </I18nextProvider>,
    )
    await userEvent.click(await screen.findByRole('button', { name: 'fr-FR' }))
    expect(server.put).toHaveBeenCalledOnce()
    act(markUnauthorized)
    server.settings = { ...saved, locale: 'nl-NL' }
    await userEvent.type(await screen.findByLabelText('Name'), NAME)
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    expect(await screen.findByRole('button', { name: 'nl-NL' })).toBeInTheDocument()

    answer({ data: saved })
    await act(() => new Promise((resolve) => setTimeout(resolve, 50)))
    expect(screen.getByRole('button', { name: 'nl-NL' })).toBeInTheDocument()
  })

  it('says that the name or password is wrong, and clears the password only', async () => {
    server.post.mockResolvedValue(refuse('SIGN_IN_FAILED'))
    renderApp()
    act(markUnauthorized)
    await userEvent.type(await screen.findByLabelText('Name'), NAME)
    await userEvent.type(screen.getByLabelText('Password'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('The name or the password is wrong.')
    expect(screen.getByLabelText('Name')).toHaveValue(NAME)
    expect(screen.getByLabelText('Password')).toHaveValue('')
  })

  it('makes the first account with the code and a password typed twice', async () => {
    server.signIn = { ...signedOut, firstAccountNeeded: true }
    renderApp()
    act(markUnauthorized)
    await userEvent.type(await screen.findByLabelText('Code from the server'), CODE)
    await userEvent.type(screen.getByLabelText('Name'), NAME)
    await userEvent.type(screen.getByLabelText('New password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('The same password again'), 'other')
    const submit = screen.getByRole('button', { name: 'Make the account' })
    expect(submit).toBeDisabled()
    await userEvent.clear(screen.getByLabelText('The same password again'))
    await userEvent.type(screen.getByLabelText('The same password again'), PASSWORD)
    await userEvent.click(submit)
    expect(await screen.findByRole('heading', { name: 'Accounts' })).toBeInTheDocument()
    expect(server.post).toHaveBeenCalledExactlyOnceWith('/api/sign-in/first', {
      code: CODE,
      name: NAME,
      password: PASSWORD,
    })
  })

  it('turns to the sign-in screen when another window made the first account', async () => {
    server.signIn = { ...signedOut, firstAccountNeeded: true }
    server.post.mockImplementation(async () => {
      server.signIn = signedOut
      return refuse('SIGN_IN_ACCOUNT_EXISTS')
    })
    renderApp()
    act(markUnauthorized)
    await userEvent.type(await screen.findByLabelText('Code from the server'), CODE)
    await userEvent.type(screen.getByLabelText('Name'), NAME)
    await userEvent.type(screen.getByLabelText('New password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('The same password again'), PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Make the account' }))
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeInTheDocument()
  })

  it.each([false, true])(
    'asks for no password where it could not be sent (first account: %s)',
    async (firstAccountNeeded) => {
      server.signIn = { signedIn: false, firstAccountNeeded, secretsAllowed: false }
      renderApp()
      act(markUnauthorized)
      expect(await screen.findByTestId('secrets-blocked')).toBeInTheDocument()
      expect(screen.queryByLabelText('Name')).not.toBeInTheDocument()
    },
  )

  it('goes on without asking when another tab has signed in', async () => {
    renderApp()
    act(markUnauthorized)
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeInTheDocument()
    server.signIn = { ...signedOut, signedIn: true }
    act(() => void window.dispatchEvent(new Event('visibilitychange')))
    expect(await screen.findByRole('heading', { name: 'Accounts' })).toBeInTheDocument()
  })

  it('says to open the app again in standalone, which has no sign-in', async () => {
    server.signIn = undefined
    server.signInError = { code: 'UNAUTHORIZED', params: {} }
    renderApp()
    act(markUnauthorized)
    expect(await screen.findByRole('alert', undefined, { timeout: 4000 })).toHaveTextContent(
      'Open the app again',
    )
    expect(screen.queryByRole('button', { name: 'Try again' })).not.toBeInTheDocument()
  })
})

describe('signing out', () => {
  it('ends the session and shows the sign-in screen', async () => {
    renderApp()
    await userEvent.click(await screen.findByRole('button', { name: 'Sign out' }))
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeInTheDocument()
    expect(server.post.mock.calls[0][0]).toBe('/api/sign-out')
  })

  it.each(['LOCKED', 'NO_BOOK'])('is offered before the book is open too (%s)', async (state) => {
    server.bookState = state
    renderApp()
    await userEvent.click(await screen.findByRole('button', { name: 'Sign out' }))
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Sign out' })).not.toBeInTheDocument()
  })

  it('is not offered in standalone', async () => {
    server.signedIn = false
    renderApp()
    expect(await screen.findByRole('button', { name: 'Lock now' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Sign out' })).not.toBeInTheDocument()
  })
})

describe('people in Settings', () => {
  it('offers sharing the current book off by default when adding an account', async () => {
    server.post.mockResolvedValue({ data: { users: [...server.users] } })
    renderApp('/settings')
    expect(await screen.findByRole('checkbox', { name: 'Share the book in use' })).not.toBeChecked()
  })

  it('shares the current book with a new account when asked', async () => {
    // The server keeps a no-break space that JavaScript's trim takes off: only the id is certain.
    const newUser = { id: 'u-3', name: 'CANARY_Café\u00a0', self: false }
    server.post
      .mockResolvedValueOnce({ data: { users: [...server.users, newUser], added: 'u-3' } })
      .mockResolvedValueOnce({ data: {} })
    renderApp('/settings')
    await userEvent.type(await screen.findByLabelText('Name'), ' CANARY_Cafe\u0301\u00a0 ')
    await userEvent.type(screen.getByLabelText('New password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('The same password again'), PASSWORD)
    await userEvent.type(screen.getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(screen.getByRole('checkbox', { name: 'Share the book in use' }))
    await userEvent.click(screen.getByRole('button', { name: 'Add' }))
    await waitFor(() => expect(server.post).toHaveBeenCalledTimes(2))
    expect(server.post).toHaveBeenNthCalledWith(2, '/api/books/{id}/people', {
      id: 'u-3',
      ownPassword: 'CANARY_OWN',
    })
    expect(await screen.findByText(/this book is shared with them/)).toBeInTheDocument()
    expect(screen.queryByText(/can open no book/)).not.toBeInTheDocument()
  })

  it('says when the new account was added but the book could not be shared', async () => {
    let answerSharing: (answer: unknown) => void = () => {}
    const sharing = new Promise<unknown>((resolve) => (answerSharing = resolve))
    server.post
      .mockResolvedValueOnce({ data: { users: server.users, added: 'u-3' } })
      .mockReturnValueOnce(sharing)
    renderApp('/settings')
    await userEvent.type(await screen.findByLabelText('Name'), 'CANARY_New')
    await userEvent.type(screen.getByLabelText('New password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('The same password again'), PASSWORD)
    await userEvent.type(screen.getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(screen.getByRole('checkbox', { name: 'Share the book in use' }))
    await userEvent.click(screen.getByRole('button', { name: 'Add' }))
    await waitFor(() => expect(server.post).toHaveBeenCalledTimes(2))
    // Nobody else can be added until it is known, which would hide the refusal: Enter included.
    await userEvent.type(screen.getByLabelText('Name'), 'CANARY_Next')
    await userEvent.type(screen.getByLabelText('New password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('The same password again'), PASSWORD)
    await userEvent.type(screen.getByLabelText('Your own password'), 'CANARY_OWN{Enter}')
    expect(server.post).toHaveBeenCalledTimes(2)
    answerSharing(refuse('USER_GONE'))
    expect(await screen.findByText(/This account has been removed or replaced/)).toBeInTheDocument()
    expect(screen.getByText(/can open no book until someone shares/)).toBeInTheDocument()
  })

  it('lists people for the book in use and offers someone to add', async () => {
    server.bookPeople = {
      people: [{ id: 'u-1', name: NAME, self: true, oidc: false }],
      others: [{ id: 'u-2', name: 'CANARY_Other', self: false, oidc: false }],
    }
    renderApp('/settings')
    expect(
      await screen.findByRole('heading', { name: 'People who can open this book' }),
    ).toBeInTheDocument()
    expect(
      await screen.findByRole('button', { name: 'Add CANARY_Other to this book' }),
    ).toBeInTheDocument()
  })

  it('adds someone to the book after the own password', async () => {
    server.post.mockResolvedValue({ data: {} })
    renderApp('/settings')
    await userEvent.click(
      await screen.findByRole('button', { name: 'Add CANARY_Other to this book' }),
    )
    const dialog = within(await screen.findByRole('dialog'))
    await userEvent.type(dialog.getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(dialog.getByRole('button', { name: 'Add' }))
    expect(server.post).toHaveBeenCalledWith('/api/books/{id}/people', {
      id: 'u-2',
      ownPassword: 'CANARY_OWN',
    })
  })

  it('lets an OIDC user confirm adding someone without asking for a password', async () => {
    server.hasSignInPassword = false
    server.bookPeople = {
      people: [{ id: 'u-1', name: NAME, self: true, oidc: true }],
      others: [{ id: 'u-2', name: 'CANARY_Local', self: false, oidc: false }],
    }
    server.post.mockResolvedValue({ data: {} })
    renderApp('/settings')
    await userEvent.click(
      await screen.findByRole('button', { name: 'Add CANARY_Local to this book' }),
    )
    const dialog = within(await screen.findByRole('dialog'))
    expect(dialog.queryByLabelText('Your own password')).not.toBeInTheDocument()
    await userEvent.click(dialog.getByRole('button', { name: 'Add' }))
    expect(server.post).toHaveBeenCalledWith('/api/books/{id}/people', { id: 'u-2' })
  })

  it('removes someone from the book after the own password', async () => {
    server.bookPeople = {
      people: [
        { id: 'u-1', name: NAME, self: true, oidc: false },
        { id: 'u-2', name: 'CANARY_Other', self: false, oidc: false },
      ],
      others: [],
    }
    server.post.mockResolvedValue({ data: {} })
    renderApp('/settings')
    await userEvent.click(
      await screen.findByRole('button', { name: 'Remove CANARY_Other from this book' }),
    )
    const dialog = within(await screen.findByRole('dialog'))
    await userEvent.type(dialog.getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(dialog.getByRole('button', { name: 'Remove' }))
    expect(server.post).toHaveBeenCalledWith('/api/books/{id}/people/remove', {
      id: 'u-2',
      ownPassword: 'CANARY_OWN',
    })
  })

  it('explains the effect of removing yourself and shows a password error', async () => {
    server.bookPeople = {
      people: [
        { id: 'u-1', name: NAME, self: true, oidc: false },
        { id: 'u-2', name: 'CANARY_Other', self: false, oidc: false },
      ],
      others: [],
    }
    server.post.mockResolvedValue(refuse('SIGN_IN_FAILED'))
    renderApp('/settings')
    await userEvent.click(
      await screen.findByRole('button', { name: `Remove ${NAME} from this book` }),
    )
    const dialog = within(await screen.findByRole('dialog'))
    expect(dialog.getByText(/You will lose access to this book/)).toBeInTheDocument()
    await userEvent.type(dialog.getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(dialog.getByRole('button', { name: 'Remove' }))
    expect(await dialog.findByRole('alert')).toHaveTextContent('The name or the password is wrong.')
  })

  it('does not offer removing the last person from the book', async () => {
    server.bookPeople = {
      people: [{ id: 'u-1', name: NAME, self: true, oidc: false }],
      others: [],
    }
    renderApp('/settings')
    expect(await screen.findByText(/The last person cannot be removed/)).toBeInTheDocument()
    expect(
      screen.queryByRole('button', { name: `Remove ${NAME} from this book` }),
    ).not.toBeInTheDocument()
  })

  it('adds someone after your own password', async () => {
    // The answer is older than the list: someone else was added at the same time.
    server.post.mockImplementation(() => {
      const users = [...server.users, { id: 'u-3', name: 'CANARY_New', self: false }]
      server.users = [...users, { id: 'u-4', name: 'CANARY_Meanwhile', self: false }]
      return Promise.resolve({ data: { users } })
    })
    renderApp('/settings')
    expect(await screen.findByText(`${NAME} (you)`)).toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('Name'), 'CANARY_New')
    await userEvent.type(screen.getByLabelText('New password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('The same password again'), PASSWORD)
    await userEvent.type(screen.getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(screen.getByRole('button', { name: 'Add' }))
    expect(await screen.findByText('CANARY_New')).toBeInTheDocument()
    expect(await screen.findByText('CANARY_Meanwhile')).toBeInTheDocument()
    expect(server.post).toHaveBeenCalledExactlyOnceWith('/api/users', {
      name: 'CANARY_New',
      password: PASSWORD,
      ownPassword: 'CANARY_OWN',
    })
    expect(screen.getByLabelText('New password')).toHaveValue('')
    expect(screen.getByLabelText('Your own password')).toHaveValue('')
  })

  it('says when a change might not survive a power cut, and no longer once it will', async () => {
    renderApp('/settings')
    expect(await screen.findByText(`${NAME} (you)`)).toBeInTheDocument()
    expect(screen.queryByText(/power cut/)).not.toBeInTheDocument()

    server.post.mockImplementationOnce(() => {
      server.unsynced = true
      server.users = [server.users[0]]
      return Promise.resolve({ data: {} })
    })
    await userEvent.click(screen.getByRole('button', { name: 'Remove CANARY_Other' }))
    const dialog = await screen.findByRole('dialog')
    await userEvent.type(within(dialog).getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Remove' }))
    expect(await screen.findByText(/A power cut could undo it/)).toBeInTheDocument()

    server.post.mockImplementationOnce(() => {
      server.unsynced = false
      return Promise.resolve({ data: {} })
    })
    await userEvent.type(screen.getByLabelText('Name'), 'CANARY_New')
    await userEvent.type(screen.getByLabelText('New password'), PASSWORD)
    await userEvent.type(screen.getByLabelText('The same password again'), PASSWORD)
    await userEvent.type(screen.getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(screen.getByRole('button', { name: 'Add' }))
    await waitFor(() => expect(screen.queryByText(/power cut/)).not.toBeInTheDocument())
  })

  it('asks again on coming back, for a change made elsewhere', async () => {
    renderApp('/settings')
    expect(await screen.findByText(`${NAME} (you)`)).toBeInTheDocument()
    expect(screen.queryByText(/power cut/)).not.toBeInTheDocument()
    server.unsynced = true
    act(() => {
      window.dispatchEvent(new Event('visibilitychange'))
    })
    expect(await screen.findByText(/A power cut could undo it/)).toBeInTheDocument()
  })

  it('removes someone after your own password', async () => {
    server.post.mockResolvedValueOnce(refuse('SIGN_IN_FAILED'))
    server.post.mockImplementationOnce(() => {
      server.users = [server.users[0]]
      return Promise.resolve({ data: { users: server.users } })
    })
    renderApp('/settings')
    await userEvent.click(await screen.findByRole('button', { name: 'Remove CANARY_Other' }))
    const dialog = within(await screen.findByRole('dialog'))
    await userEvent.type(dialog.getByLabelText('Your own password'), 'wrong')
    await userEvent.click(dialog.getByRole('button', { name: 'Remove' }))
    expect(await dialog.findByRole('alert')).toHaveTextContent('password is wrong')
    await userEvent.type(dialog.getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(dialog.getByRole('button', { name: 'Remove' }))
    await waitFor(() => expect(screen.queryByText('CANARY_Other')).not.toBeInTheDocument())
    expect(server.post).toHaveBeenLastCalledWith('/api/users/remove', {
      id: 'u-2',
      ownPassword: 'CANARY_OWN',
    })
    // The last account cannot be removed, so it is not offered.
    expect(screen.queryByRole('button', { name: `Remove ${NAME}` })).not.toBeInTheDocument()
  })

  it('removes nobody when the account was replaced meanwhile, and reads the list again', async () => {
    renderApp('/settings')
    await userEvent.click(await screen.findByRole('button', { name: 'Remove CANARY_Other' }))
    const dialog = within(await screen.findByRole('dialog'))
    // Someone else removes the account and adds the same name again, and another person.
    server.users = [
      server.users[0],
      { id: 'u-5', name: 'CANARY_Other', self: false },
      { id: 'u-6', name: 'CANARY_Meanwhile', self: false },
    ]
    server.post.mockResolvedValueOnce(refuse('USER_GONE'))
    await userEvent.type(dialog.getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(dialog.getByRole('button', { name: 'Remove' }))
    expect(await dialog.findByRole('alert')).toHaveTextContent('nothing was changed')
    expect(server.post).toHaveBeenLastCalledWith('/api/users/remove', {
      id: 'u-2',
      ownPassword: 'CANARY_OWN',
    })
    expect(await screen.findByText('CANARY_Meanwhile')).toBeInTheDocument()
    // The confirmation was for the account that has gone, so it cannot be sent for the new one.
    expect(dialog.queryByRole('button', { name: 'Remove' })).not.toBeInTheDocument()

    await userEvent.click(dialog.getAllByRole('button', { name: 'Close' })[0])
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    await userEvent.click(screen.getByRole('button', { name: 'Remove CANARY_Other' }))
    const again = within(await screen.findByRole('dialog'))
    await userEvent.type(again.getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(again.getByRole('button', { name: 'Remove' }))
    await waitFor(() =>
      expect(server.post).toHaveBeenLastCalledWith('/api/users/remove', {
        id: 'u-5',
        ownPassword: 'CANARY_OWN',
      }),
    )
  })

  it('shows the sign-in screen at once after removing yourself', async () => {
    server.post.mockResolvedValue({ data: { users: [server.users[1]] } })
    renderApp('/settings')
    await userEvent.click(await screen.findByRole('button', { name: `Remove ${NAME}` }))
    const dialog = within(await screen.findByRole('dialog'))
    await userEvent.type(dialog.getByLabelText('Your own password'), 'CANARY_OWN')
    await userEvent.click(dialog.getByRole('button', { name: 'Remove' }))
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeInTheDocument()
    expect(screen.queryByText('CANARY_Other')).not.toBeInTheDocument()
  })

  it('changes your own password, after the current one and the new one twice', async () => {
    server.post.mockResolvedValueOnce(refuse('SIGN_IN_FAILED'))
    renderApp('/settings')
    await userEvent.click(await screen.findByRole('button', { name: 'Change your password' }))
    const dialog = within(await screen.findByRole('dialog'))
    const submit = dialog.getByRole('button', { name: 'Change' })
    await userEvent.type(dialog.getByLabelText('Current password'), 'wrong')
    await userEvent.type(dialog.getByLabelText('New password'), PASSWORD)
    await userEvent.type(dialog.getByLabelText('The same password again'), 'other')
    expect(submit).toBeDisabled()
    await userEvent.clear(dialog.getByLabelText('The same password again'))
    await userEvent.type(dialog.getByLabelText('The same password again'), PASSWORD)
    await userEvent.click(submit)
    expect(await dialog.findByRole('alert')).toHaveTextContent('password is wrong')
    expect(dialog.getByLabelText('Current password')).toHaveValue('')
    await userEvent.type(dialog.getByLabelText('Current password'), 'CANARY_OWN')
    await userEvent.click(submit)
    expect(await screen.findByText('Your password has been changed.')).toBeInTheDocument()
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(server.post).toHaveBeenLastCalledWith('/api/users/password', {
      password: PASSWORD,
      ownPassword: 'CANARY_OWN',
    })
  })

  it('cannot be closed while the password change is under way', async () => {
    let answer: (response: unknown) => void = () => {}
    server.post.mockImplementation(() => new Promise((resolve) => (answer = resolve)))
    renderApp('/settings')
    await userEvent.click(await screen.findByRole('button', { name: 'Change your password' }))
    const dialog = within(await screen.findByRole('dialog'))
    await userEvent.type(dialog.getByLabelText('Current password'), 'CANARY_OWN')
    await userEvent.type(dialog.getByLabelText('New password'), PASSWORD)
    await userEvent.type(dialog.getByLabelText('The same password again'), PASSWORD)
    await userEvent.click(dialog.getByRole('button', { name: 'Change' }))
    for (const cancel of dialog.getAllByRole('button', { name: 'Cancel' }))
      expect(cancel).toBeDisabled()
    await userEvent.keyboard('{Escape}')
    expect(screen.getByRole('dialog')).toBeInTheDocument()
    answer({ data: {} })
    expect(await screen.findByText('Your password has been changed.')).toBeInTheDocument()
  })

  it('offers no password change where a password could not be sent', async () => {
    server.secretsAllowed = false
    renderApp('/settings')
    expect(await screen.findByText(`${NAME} (you)`)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Change your password' })).not.toBeInTheDocument()
  })

  it('is not shown in standalone', async () => {
    server.signedIn = false
    renderApp('/settings')
    expect(await screen.findByRole('heading', { name: 'Settings' })).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'People' })).not.toBeInTheDocument()
  })
})

describe('unlocking the book with your sign-in password', () => {
  it("is turned on with your own password and the book's, and off with your own", async () => {
    server.post.mockResolvedValueOnce(refuse('UNLOCK_FAILED'))
    server.post.mockResolvedValueOnce({ data: { on: true } })
    server.post.mockResolvedValueOnce({ data: { on: false } })
    renderApp('/settings')
    expect(await screen.findByTestId('sign-in-unlock-state')).toHaveTextContent('does not unlock')
    await userEvent.click(screen.getByRole('button', { name: 'Turn on' }))
    const own = screen.getByLabelText('Your sign-in password')
    const book = screen.getByLabelText("The book's password")
    await userEvent.type(own, 'CANARY_OWN')
    expect(screen.getByRole('button', { name: 'Turn on' })).toBeDisabled()
    await userEvent.type(book, 'wrong')
    await userEvent.click(screen.getByRole('button', { name: 'Turn on' }))
    expect(await screen.findByRole('alert')).toHaveTextContent("not the book's password")
    expect(own).toHaveValue('')
    expect(book).toHaveValue('')
    await userEvent.type(own, 'CANARY_OWN')
    await userEvent.type(book, PASSWORD)
    await userEvent.click(screen.getByRole('button', { name: 'Turn on' }))
    await waitFor(() =>
      expect(screen.getByTestId('sign-in-unlock-state')).toHaveTextContent('unlocks the book'),
    )
    expect(server.post).toHaveBeenLastCalledWith('/api/users/book-unlock', {
      ownPassword: 'CANARY_OWN',
      bookPassword: PASSWORD,
    })

    await userEvent.click(screen.getByRole('button', { name: 'Turn off' }))
    expect(screen.queryByLabelText("The book's password")).not.toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('Your sign-in password'), 'CANARY_OWN')
    await userEvent.click(screen.getByRole('button', { name: 'Turn off' }))
    await waitFor(() =>
      expect(screen.getByTestId('sign-in-unlock-state')).toHaveTextContent('does not unlock'),
    )
    expect(server.post).toHaveBeenLastCalledWith('/api/users/book-unlock/off', {
      ownPassword: 'CANARY_OWN',
    })
  })

  it('reads the accounts again after turning it on, which writes them', async () => {
    server.unsynced = true
    server.post.mockImplementationOnce(() => {
      server.unsynced = false
      return Promise.resolve({ data: { on: true } })
    })
    renderApp('/settings')
    expect(await screen.findByText(/A power cut could undo it/)).toBeInTheDocument()
    await userEvent.click(await screen.findByRole('button', { name: 'Turn on' }))
    await userEvent.type(screen.getByLabelText('Your sign-in password'), 'CANARY_OWN')
    await userEvent.type(screen.getByLabelText("The book's password"), `${PASSWORD}{Enter}`)
    await waitFor(() => expect(screen.queryByText(/power cut/)).not.toBeInTheDocument())
  })

  it('does what the form was opened for, though another window has turned it on meanwhile', async () => {
    server.post.mockResolvedValueOnce({ data: { on: true } })
    renderApp('/settings')
    await userEvent.click(await screen.findByRole('button', { name: 'Turn on' }))
    await userEvent.type(screen.getByLabelText('Your sign-in password'), 'CANARY_OWN')
    await userEvent.type(screen.getByLabelText("The book's password"), PASSWORD)
    server.bookUnlock = true
    act(() => {
      window.dispatchEvent(new Event('visibilitychange'))
    })
    await waitFor(() =>
      expect(screen.getByTestId('sign-in-unlock-state')).not.toHaveTextContent('does not unlock'),
    )
    await userEvent.type(screen.getByLabelText("The book's password"), '{Enter}')
    expect(server.post).toHaveBeenLastCalledWith('/api/users/book-unlock', {
      ownPassword: 'CANARY_OWN',
      bookPassword: PASSWORD,
    })
  })

  it('is asked again when another window changes the password, and on coming back', async () => {
    server.bookUnlock = true
    const client = renderApp('/settings')
    const state = await screen.findByTestId('sign-in-unlock-state')
    expect(state).not.toHaveTextContent('does not unlock')
    // The recovery key was used in another window: every sign-in password's wrap is gone.
    server.bookUnlock = false
    act(() =>
      applyBookStatus(client, { state: 'UNLOCKED', encrypted: true, passwordChanges: 1 } as never),
    )
    await waitFor(() => expect(state).toHaveTextContent('does not unlock'))

    server.bookUnlock = true
    act(() => {
      window.dispatchEvent(new Event('visibilitychange'))
    })
    await waitFor(() => expect(state).not.toHaveTextContent('does not unlock'))
  })

  it.each(['a book without a password', 'a window that may send no password'])(
    'is not offered for %s',
    async (why) => {
      if (why.startsWith('a book')) server.encrypted = false
      else server.secretsAllowed = false
      renderApp('/settings')
      expect(await screen.findByText(`${NAME} (you)`)).toBeInTheDocument()
      expect(
        screen.queryByRole('heading', { name: 'Unlock the book when you sign in' }),
      ).not.toBeInTheDocument()
    },
  )
})

describe('signing in through an OIDC provider', () => {
  const URL = 'https://id.example.invalid/authorize?state=CANARY_STATE'
  const BUTTON = 'Sign in with single sign-on'

  beforeEach(() => {
    server.signIn = { ...signedOut, oidc: true }
    server.post = vi.fn(async () => ({ data: { url: URL } }))
  })

  it('is offered only where the server has a provider', async () => {
    server.signIn = signedOut
    renderApp()
    act(markUnauthorized)
    expect(await screen.findByLabelText('Password')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: BUTTON })).not.toBeInTheDocument()
  })

  it('goes to the provider, and says that it does not unlock the book', async () => {
    renderApp()
    act(markUnauthorized)
    expect(await screen.findByText(/does not unlock the book/)).toBeInTheDocument()
    expect(screen.getByLabelText('Password')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: BUTTON }))
    await waitFor(() => expect(leaveFor).toHaveBeenCalledExactlyOnceWith(URL))
    expect(server.post).toHaveBeenCalledExactlyOnceWith('/api/sign-in/oidc', undefined)
  })

  it('says so when the provider cannot be reached', async () => {
    server.post = vi.fn(async () => refuse('OIDC_UNAVAILABLE'))
    renderApp()
    act(markUnauthorized)
    await userEvent.click(await screen.findByRole('button', { name: BUTTON }))
    expect(await screen.findByRole('alert')).toHaveTextContent('could not be reached')
    expect(leaveFor).not.toHaveBeenCalled()
  })

  it.each([
    ['OIDC_USER_NOT_ALLOWED', 'does not let you in'],
    ['OIDC_SIGN_IN_FAILED', 'was not completed'],
  ])('says why a sign-in failed when it comes back with %s', async (code, text) => {
    renderApp(`/?signInError=${code}`)
    act(markUnauthorized)
    expect(await screen.findByRole('alert')).toHaveTextContent(text)
  })

  it('shows nothing for a code the server does not send', async () => {
    renderApp('/?signInError=CANARY_CODE')
    act(markUnauthorized)
    expect(await screen.findByRole('button', { name: BUTTON })).toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it('is offered before there is an account, which it does not need', async () => {
    server.signIn = { ...signedOut, oidc: true, firstAccountNeeded: true }
    renderApp()
    act(markUnauthorized)
    expect(await screen.findByRole('button', { name: BUTTON })).toBeInTheDocument()
    expect(screen.getByLabelText('Code from the server')).toBeInTheDocument()
  })

  it('is not offered where the session would cross the network in clear', async () => {
    server.signIn = { ...signedOut, oidc: true, secretsAllowed: false }
    renderApp()
    act(markUnauthorized)
    expect(await screen.findByTestId('secrets-blocked')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: BUTTON })).not.toBeInTheDocument()
  })

  it('leaves the people as they are for someone without a password here', async () => {
    server.oidc = true
    server.hasSignInPassword = false
    server.users = server.users.map((u) => ({ ...u, self: false }))
    renderApp('/settings')
    expect(await screen.findByText(NAME)).toBeInTheDocument()
    expect(screen.getByText(/you have no password here/)).toBeInTheDocument()
    expect(screen.getByText(/They are not in this list/)).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Add someone' })).not.toBeInTheDocument()
    expect(screen.queryByTestId('sign-in-unlock-state')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: `Remove ${NAME}` })).not.toBeInTheDocument()
  })

  it("asks for the book's own password on the unlock screen, and says which it is", async () => {
    server.bookState = 'LOCKED'
    server.hasSignInPassword = false
    renderApp()
    expect(await screen.findByText(/not the one you sign in with/)).toBeInTheDocument()
  })

  it('does not say so to someone who signed in with a password here', async () => {
    server.bookState = 'LOCKED'
    renderApp()
    expect(await screen.findByRole('heading', { name: 'Unlock your book' })).toBeInTheDocument()
    expect(screen.queryByText(/not the one you sign in with/)).not.toBeInTheDocument()
  })
})
