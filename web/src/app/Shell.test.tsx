import { QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { App } from './App'

vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string) => {
      let data: unknown = { status: 'ok' }
      if (path === '/api/book/state')
        data = { state: 'UNLOCKED', encrypted: true, secretsAllowed: true }
      else if (path === '/api/accounts') data = { groups: [], accounts: [] }
      else if (path === '/api/bills') data = { bills: [] }
      return { data, error: undefined }
    }),
  },
}))

const ENTRIES = [
  'Home',
  'Accounts',
  'Bills',
  'Investments',
  'Payees',
  'Categories',
  'Import',
  'Settings',
  'About',
]

/** A window of the given form, which `resize` changes; jsdom has no layout, so only the media query says. */
function windowOf(narrow: boolean) {
  let matches = narrow
  const listeners = new Set<(event: MediaQueryListEvent) => void>()
  vi.spyOn(window, 'matchMedia').mockImplementation(
    (query) =>
      ({
        get matches() {
          return query.startsWith('(max-width') && matches
        },
        media: query,
        onchange: null,
        addEventListener: (_: string, l: (event: MediaQueryListEvent) => void) => {
          if (query.startsWith('(max-width')) listeners.add(l)
        },
        removeEventListener: (_: string, l: (event: MediaQueryListEvent) => void) =>
          listeners.delete(l),
        addListener: () => {},
        removeListener: () => {},
        dispatchEvent: () => false,
      }) as MediaQueryList,
  )
  return {
    resize(toNarrow: boolean) {
      matches = toNarrow
      act(() => listeners.forEach((l) => l({ matches: toNarrow } as MediaQueryListEvent)))
    },
  }
}

function renderApp() {
  render(
    <I18nextProvider i18n={createI18n('en')}>
      <QueryClientProvider client={createQueryClient()}>
        <MemoryRouter>
          <App />
        </MemoryRouter>
      </QueryClientProvider>
    </I18nextProvider>,
  )
}

const openButton = () => screen.findByRole('button', { name: 'Open menu' })

afterEach(() => {
  vi.restoreAllMocks()
})

describe('header menu in a narrow window', () => {
  it('puts every entry and the server state behind a menu button', async () => {
    windowOf(true)
    renderApp()
    const button = await openButton()
    expect(button).toHaveAttribute('aria-expanded', 'false')
    expect(screen.queryByRole('navigation')).not.toBeInTheDocument()

    await userEvent.click(button)

    const menu = await screen.findByRole('dialog', { name: 'Menu' })
    const links = within(within(menu).getByRole('navigation')).getAllByRole('link')
    expect(links.map((l) => l.textContent)).toEqual(ENTRIES)
    expect(await within(menu).findByText('Server: Running')).toBeInTheDocument()
    expect(button).toHaveAttribute('aria-expanded', 'true')
  })

  it('keeps Lock now and the theme button in the header', async () => {
    windowOf(true)
    renderApp()
    const header = within(await screen.findByRole('banner'))
    expect(await header.findByRole('button', { name: 'Lock now' })).toBeInTheDocument()
    expect(header.getByRole('button', { name: /light and dark/ })).toBeInTheDocument()
  })

  it('closes after an entry is chosen', async () => {
    windowOf(true)
    renderApp()
    await userEvent.click(await openButton())
    await userEvent.click(await screen.findByRole('link', { name: 'About' }))
    expect(await screen.findByRole('heading', { name: 'About' })).toBeInTheDocument()
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('is opened, walked and left by keyboard', async () => {
    windowOf(true)
    renderApp()
    const button = await openButton()
    button.focus()
    await userEvent.keyboard('{Enter}')
    const menu = await screen.findByRole('dialog', { name: 'Menu' })

    const settings = within(menu).getByRole('link', { name: 'Settings' })
    for (let i = 0; i < ENTRIES.length + 2 && document.activeElement !== settings; i++)
      await userEvent.tab()
    expect(settings).toHaveFocus()
    await userEvent.keyboard('{Enter}')
    expect(await screen.findByRole('heading', { name: 'Settings' })).toBeInTheDocument()
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())

    await userEvent.click(button)
    await screen.findByRole('dialog', { name: 'Menu' })
    await userEvent.keyboard('{Escape}')
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('has a close button', async () => {
    windowOf(true)
    renderApp()
    await userEvent.click(await openButton())
    await userEvent.click(await screen.findByRole('button', { name: 'Close menu' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('gives way to the full menu when the window widens, and starts closed again', async () => {
    const view = windowOf(true)
    renderApp()
    await userEvent.click(await openButton())
    await screen.findByRole('dialog')

    view.resize(false)
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Open menu' })).not.toBeInTheDocument()
    expect(within(screen.getByRole('navigation')).getAllByRole('link')).toHaveLength(ENTRIES.length)

    view.resize(true)
    expect(await openButton()).toHaveAttribute('aria-expanded', 'false')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })
})
