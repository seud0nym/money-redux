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
      return { data, error: undefined, response: { ok: true } }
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

// jsdom has no layout, so the widths the header measures are made up: the logo, the hidden copy of
// the menu (its icons, and the server's state by the length of its text, as a longer language is
// wider) and the buttons.
const LOGO = 120
const ACTIONS = 80
const ICON = 40
const PER_LETTER = 10

/**
 * An open tooltip. jsdom lays nothing out, so Mantine takes the button for scrolled out of view and
 * hides its tooltip as soon as it has placed it: a look-up of visible ones finds it only if it is
 * quicker. A closed tooltip is not in the page at all.
 */
const SHOWN = { hidden: true }

/** A window of the given width, which `resize` changes. */
function windowOf(initial: number) {
  let width = initial
  const observers = new Set<() => void>()
  vi.stubGlobal(
    'ResizeObserver',
    class {
      private callback: () => void
      constructor(callback: () => void) {
        this.callback = callback
      }
      observe() {
        observers.add(this.callback)
      }
      unobserve() {}
      disconnect() {
        observers.delete(this.callback)
      }
    },
  )
  vi.spyOn(HTMLElement.prototype, 'offsetWidth', 'get').mockImplementation(function (
    this: HTMLElement,
  ) {
    if (this instanceof HTMLImageElement) return LOGO
    if (this.hasAttribute('data-menu-ruler')) {
      const icons = this.querySelectorAll('[data-menu-entry]').length
      return icons * ICON + this.textContent.length * PER_LETTER
    }
    if (this.closest('header') && this.querySelector(':scope > button')) return ACTIONS
    if (this.parentElement?.tagName === 'HEADER') return width
    return 0
  })
  return {
    resize(to: number) {
      width = to
      act(() => observers.forEach((notify) => notify()))
    },
  }
}

function renderApp(language = 'en') {
  render(
    <I18nextProvider i18n={createI18n(language)}>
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
  vi.unstubAllGlobals()
})

// The English header needs about 710 here, the pseudo-locale's over 800.
const NARROW = 600
const WIDE = 750

describe('header menu in a narrow window', () => {
  it('puts every entry and the server state behind a menu button', async () => {
    windowOf(NARROW)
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

  it('names each entry in words beside its icon, and marks the page being shown', async () => {
    windowOf(NARROW)
    renderApp()
    await userEvent.click(await openButton())
    const menu = within(await screen.findByRole('dialog', { name: 'Menu' }))

    for (const link of menu.getAllByRole('link')) {
      expect(link.querySelector('svg')).toHaveAttribute('aria-hidden', 'true')
    }
    expect(menu.getByRole('link', { name: 'Home' })).toHaveAttribute('aria-current', 'page')
    expect(menu.getByRole('link', { name: 'About' })).not.toHaveAttribute('aria-current')
  })

  it('keeps Lock now and the theme button in the header', async () => {
    windowOf(NARROW)
    renderApp()
    const header = within(await screen.findByRole('banner'))
    expect(await header.findByRole('button', { name: 'Lock now' })).toBeInTheDocument()
    expect(header.getByRole('button', { name: /light and dark/ })).toBeInTheDocument()
  })

  it('closes after an entry is chosen', async () => {
    windowOf(NARROW)
    renderApp()
    await userEvent.click(await openButton())
    await userEvent.click(await screen.findByRole('link', { name: 'About' }))
    expect(await screen.findByRole('heading', { name: 'About' })).toBeInTheDocument()
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('is opened, walked and left by keyboard', async () => {
    windowOf(NARROW)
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
    windowOf(NARROW)
    renderApp()
    await userEvent.click(await openButton())
    await userEvent.click(await screen.findByRole('button', { name: 'Close menu' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('gives way to the full menu when the window widens, and starts closed again', async () => {
    const view = windowOf(NARROW)
    renderApp()
    await userEvent.click(await openButton())
    await screen.findByRole('dialog')

    view.resize(WIDE)
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Open menu' })).not.toBeInTheDocument()
    expect(within(screen.getByRole('navigation')).getAllByRole('link')).toHaveLength(ENTRIES.length)

    view.resize(NARROW)
    expect(await openButton()).toHaveAttribute('aria-expanded', 'false')
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
  })
})

describe('header menu with longer translations', () => {
  it('shows the full menu in English at a width that holds it', async () => {
    windowOf(WIDE)
    renderApp()
    expect(within(await screen.findByRole('navigation')).getAllByRole('link')).toHaveLength(
      ENTRIES.length,
    )
    expect(screen.queryByRole('button', { name: 'Open menu' })).not.toBeInTheDocument()
  })

  it('collapses at the same width when the entries are longer', async () => {
    windowOf(WIDE)
    renderApp('pseudo')
    expect(await screen.findByRole('button', { name: /Öþéñ ɱéñü/ })).toBeInTheDocument()
    expect(screen.queryByRole('navigation')).not.toBeInTheDocument()
  })
})

describe('header menu of icons', () => {
  const menu = async () => within(await screen.findByRole('navigation'))

  it('shows each entry as an icon that is named for assistive technology', async () => {
    windowOf(WIDE)
    renderApp()
    const nav = await menu()
    for (const name of ENTRIES) {
      const link = nav.getByRole('link', { name })
      expect(link).toHaveTextContent('')
      expect(link.querySelector('svg')).toHaveAttribute('aria-hidden', 'true')
    }
  })

  it('shows the name in a tooltip on hover', async () => {
    windowOf(WIDE)
    renderApp()
    await userEvent.hover((await menu()).getByRole('link', { name: 'Payees' }))
    expect(await screen.findByRole('tooltip', SHOWN)).toHaveTextContent('Payees')
  })

  it('shows the name in a tooltip on keyboard focus', async () => {
    windowOf(WIDE)
    renderApp()
    const home = (await menu()).getByRole('link', { name: 'Home' })
    for (let i = 0; i < 5 && document.activeElement !== home; i++) await userEvent.tab()
    expect(home).toHaveFocus()
    expect(await screen.findByRole('tooltip', SHOWN)).toHaveTextContent('Home')
  })

  it('marks only the page being shown', async () => {
    windowOf(WIDE)
    renderApp()
    const nav = await menu()
    expect(nav.getByRole('link', { name: 'Home' })).toHaveAttribute('aria-current', 'page')

    await userEvent.click(nav.getByRole('link', { name: 'About' }))

    expect(nav.getByRole('link', { name: 'About' })).toHaveAttribute('aria-current', 'page')
    expect(nav.getByRole('link', { name: 'Home' })).not.toHaveAttribute('aria-current')
  })
})
