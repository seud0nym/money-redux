import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { SettingsPage } from './SettingsPage'

// Synthetic data only.
const current = { locale: 'en-US', fyStartMonth: 1, fyStartDay: 1, firstDayOfWeek: 7 }

const get = vi.fn()
const put = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...args: unknown[]) => get(...args),
    PUT: (...args: unknown[]) => put(...args),
  },
}))

function renderPage() {
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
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
      data: { locale: 'en-AU', fyStartMonth: 7, fyStartDay: 1, firstDayOfWeek: 1 },
    })
    renderPage()
    const user = userEvent.setup()
    const locale = await screen.findByLabelText('Locale')
    await user.clear(locale)
    await user.type(locale, 'en-AU')
    await user.selectOptions(screen.getByLabelText('Financial year starts in'), 'July')
    await user.selectOptions(screen.getByLabelText('First day of the week'), 'Monday')
    await user.click(screen.getByRole('button', { name: 'Save' }))

    expect(await screen.findByText('Settings saved.')).toBeInTheDocument()
    expect(put).toHaveBeenCalledWith('/api/settings', {
      body: { locale: 'en-AU', fyStartMonth: 7, fyStartDay: 1, firstDayOfWeek: 1 },
    })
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
    const view = renderPage()
    expect(await screen.findByLabelText('Locale')).toHaveValue('en-US')
    view.unmount()
    get.mockResolvedValue({ data: { ...current, locale: 'en-AU' } })
    renderPage()
    expect(await screen.findByLabelText('Locale')).toHaveValue('en-AU')
    expect(get).toHaveBeenCalledTimes(2)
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
