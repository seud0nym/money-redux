import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { hasUnsaved } from '../app/unsaved'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { FORMAT_SETTINGS_KEY } from './FormatSettings'
import { SettingsPage } from './SettingsPage'

// Synthetic data only.
const current = { locale: 'en-US', fyStartMonth: 1, fyStartDay: 1, firstDayOfWeek: 7, version: 10 }

const get = vi.fn()
const put = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    // The account number section reads its own setting (AccountNumberSettings.test.tsx).
    GET: (path: string, ...args: unknown[]) =>
      path === '/api/book/account-numbers'
        ? Promise.resolve({ data: { keepFull: false, accounts: 0 } })
        : get(path, ...args),
    PUT: (...args: unknown[]) => put(...args),
  },
}))

function newClient() {
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  return client
}

function renderPage(client = newClient()) {
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <SettingsPage />
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

describe('SettingsPage', () => {
  beforeEach(() => get.mockResolvedValue({ data: current }))
  afterEach(() => {
    get.mockReset()
    put.mockReset()
  })

  it('shows the four settings as loaded', async () => {
    renderPage()
    expect(await screen.findByLabelText('Locale')).toHaveValue('en-US')
    expect(screen.getByLabelText('Financial year starts in')).toHaveValue('1')
    expect(screen.getByLabelText('Financial year starts on day')).toHaveValue('1')
    expect(screen.getByLabelText('First day of the week')).toHaveValue('7')
    expect(screen.getByRole('option', { name: 'July' })).toBeInTheDocument()
    expect(screen.getByRole('option', { name: 'Monday' })).toBeInTheDocument()
  })

  it('saves every field and confirms', async () => {
    put.mockResolvedValue({
      data: { locale: 'en-AU', fyStartMonth: 7, fyStartDay: 1, firstDayOfWeek: 1, version: 11 },
    })
    renderPage()
    const user = userEvent.setup()
    const locale = await screen.findByLabelText('Locale')
    await user.clear(locale)
    expect(hasUnsaved()).toBe(true)
    await user.type(locale, 'en-AU')
    await user.selectOptions(screen.getByLabelText('Financial year starts in'), 'July')
    await user.selectOptions(screen.getByLabelText('First day of the week'), 'Monday')
    await user.click(screen.getByRole('button', { name: 'Save' }))

    expect(await screen.findByText('Settings saved.')).toBeInTheDocument()
    expect(hasUnsaved()).toBe(false)
    expect(put).toHaveBeenCalledWith('/api/settings', {
      body: { locale: 'en-AU', fyStartMonth: 7, fyStartDay: 1, firstDayOfWeek: 1, version: 10 },
    })
    // The next save is made from the version the last one answered with.
    await user.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(put).toHaveBeenCalledTimes(2))
    expect(put.mock.calls[1][1].body.version).toBe(11)
  })

  it.each([
    ['locale', 'Locale', 'Locale is not valid.'],
    ['fyStartMonth', 'Financial year starts in', 'Financial year start month is not valid.'],
    ['fyStartDay', 'Financial year starts on day', 'Financial year start day is not valid.'],
    ['firstDayOfWeek', 'First day of the week', 'First day of the week is not valid.'],
  ])('shows a refused %s against that field, from the catalogue', async (field, label, text) => {
    put.mockResolvedValue({
      // The server's own wording, if it ever sent any, must not reach the screen.
      error: { code: 'BAD_REQUEST', params: { field }, message: 'canary server text' },
    })
    renderPage()
    const user = userEvent.setup()
    await user.click(await screen.findByRole('button', { name: 'Save' }))

    const input = await screen.findByLabelText(label)
    expect(await screen.findByText(text)).toBeInTheDocument()
    expect(input).toHaveAttribute('aria-invalid', 'true')
    expect(screen.queryByText(/canary server text/)).not.toBeInTheDocument()
    expect(screen.queryByText('Settings saved.')).not.toBeInTheDocument()
  })

  it('shows a refusal that names no setting above the form', async () => {
    put.mockResolvedValue({ error: { code: 'NOT_FOUND', params: {} } })
    renderPage()
    const user = userEvent.setup()
    await user.click(await screen.findByRole('button', { name: 'Save' }))
    expect(await screen.findByText('Not found: it may have been deleted.')).toBeInTheDocument()
    expect(screen.getByLabelText('Locale')).not.toHaveAttribute('aria-invalid', 'true')
  })

  it('reads the settings afresh when the page is opened again', async () => {
    // One client across both visits, as in the app, so a cached read could be reused.
    const client = newClient()
    const view = renderPage(client)
    expect(await screen.findByLabelText('Locale')).toHaveValue('en-US')
    view.unmount()
    // The read is dropped once the page is closed (a timer, so wait for it).
    await waitFor(() => expect(client.getQueryCache().getAll()).toHaveLength(0))
    get.mockResolvedValue({ data: { ...current, locale: 'en-AU' } })
    renderPage(client)
    expect(await screen.findByLabelText('Locale')).toHaveValue('en-AU')
    expect(get).toHaveBeenCalledTimes(2)
  })

  it('does not keep a save that finishes after the page was closed as the read', async () => {
    let finish: (v: unknown) => void = () => {}
    put.mockReturnValue(new Promise((resolve) => (finish = resolve)))
    const client = newClient()
    const view = renderPage(client)
    const user = userEvent.setup()
    await user.click(await screen.findByRole('button', { name: 'Save' }))
    view.unmount()
    await waitFor(() => expect(client.getQueryCache().getAll()).toHaveLength(0))
    finish({ data: { ...current, locale: 'en-AU' } })
    await new Promise((r) => setTimeout(r, 20))
    expect(client.getQueryCache().getAll()).toHaveLength(0)
    get.mockResolvedValue({ data: { ...current, locale: 'en-GB' } })
    renderPage(client)
    expect(await screen.findByLabelText('Locale')).toHaveValue('en-GB')
  })

  it('reloads the settings when a save is refused as stale, and saves from the new version', async () => {
    put.mockResolvedValueOnce({ error: { code: 'STALE', params: {} } })
    renderPage()
    const user = userEvent.setup()
    const locale = await screen.findByLabelText('Locale')
    await user.clear(locale)
    await user.type(locale, 'en-AU')
    get.mockResolvedValue({ data: { ...current, locale: 'en-GB', fyStartMonth: 4, version: 12 } })
    await user.click(screen.getByRole('button', { name: 'Save' }))

    expect(await screen.findByText(/changed elsewhere, so nothing was saved/)).toBeInTheDocument()
    expect(locale).toHaveValue('en-GB')
    expect(screen.getByLabelText('Financial year starts in')).toHaveValue('4')
    expect(screen.queryByText(/This transaction/)).not.toBeInTheDocument()
    expect(screen.queryByText('Settings saved.')).not.toBeInTheDocument()

    put.mockResolvedValue({ data: { ...current, locale: 'en-GB', version: 13 } })
    await user.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByText('Settings saved.')).toBeInTheDocument()
    expect(put.mock.calls[1][1].body.version).toBe(12)
    expect(screen.queryByText(/changed elsewhere/)).not.toBeInTheDocument()
  })

  it('formats with the settings a retry reads, after the reload of a stale save failed', async () => {
    put.mockResolvedValue({ error: { code: 'STALE', params: {} } })
    const client = newClient()
    client.setQueryData(FORMAT_SETTINGS_KEY, current)
    renderPage(client)
    const user = userEvent.setup()
    await screen.findByLabelText('Locale')
    get.mockResolvedValueOnce({ error: { code: 'INTERNAL_ERROR', params: {} } })
    await user.click(screen.getByRole('button', { name: 'Save' }))
    expect(await screen.findByText('The settings could not be loaded.')).toBeInTheDocument()

    const newer = { ...current, locale: 'en-GB', version: 12 }
    get.mockResolvedValue({ data: newer })
    await user.click(screen.getByRole('button', { name: 'Try again' }))
    expect(await screen.findByLabelText('Locale')).toHaveValue('en-GB')
    await waitFor(() => expect(client.getQueryData(FORMAT_SETTINGS_KEY)).toEqual(newer))
  })

  it('shows a failed load with a retry', async () => {
    get.mockResolvedValueOnce({ error: { code: 'INTERNAL_ERROR', params: {} } })
    renderPage()
    const user = userEvent.setup()
    expect(await screen.findByText('The settings could not be loaded.')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'Try again' }))
    expect(await screen.findByLabelText('Locale')).toHaveValue('en-US')
  })
})
