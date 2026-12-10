import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { formatDate } from '../lib/date'
import { formatMoney } from '../lib/money'
import { FORMAT_SETTINGS_KEY, FormatSettingsProvider, useFormatSettings } from './FormatSettings'

const get = vi.hoisted(() => vi.fn())
vi.mock('../api/client', () => ({ api: { GET: get } }))

function Probe() {
  const { locale, firstDayOfWeek } = useFormatSettings()
  const out = [
    formatMoney(123456789, 'EUR', 2, locale),
    formatDate('2026-03-04', locale),
    String(firstDayOfWeek ?? 'unset'),
  ].join(' | ')
  return <p data-testid="out">{out}</p>
}

function renderProbe(client = new QueryClient()) {
  render(
    <QueryClientProvider client={client}>
      <FormatSettingsProvider>
        <Probe />
      </FormatSettingsProvider>
    </QueryClientProvider>,
  )
  return client
}

const settings = (locale: string, firstDayOfWeek = 1) => ({
  locale,
  fyStartMonth: 7,
  fyStartDay: 1,
  firstDayOfWeek,
})

describe('FormatSettingsProvider', () => {
  afterEach(() => get.mockReset())

  it('formats money and dates with the stored locale, not the browser language', async () => {
    get.mockResolvedValue({ data: settings('de-DE') })
    renderProbe()
    await waitFor(() =>
      expect(screen.getByTestId('out')).toHaveTextContent('1.234.567,89 € | 04.03.26 | 1'),
    )
  })

  it('uses the browser locale only while settings are loading, and if the read fails', async () => {
    get.mockReturnValue(new Promise(() => {}))
    renderProbe()
    const browser = `${formatMoney(123456789, 'EUR', 2)} | ${formatDate('2026-03-04')} | unset`
    expect(screen.getByTestId('out').textContent).toBe(browser)
  })

  it('falls back to the browser locale on a failed read', async () => {
    get.mockResolvedValue({ error: { code: 'INTERNAL' } })
    renderProbe()
    await waitFor(() => expect(get).toHaveBeenCalled())
    const browser = `${formatMoney(123456789, 'EUR', 2)} | ${formatDate('2026-03-04')} | unset`
    expect(screen.getByTestId('out').textContent).toBe(browser)
  })

  it('reformats without a reload when the settings change', async () => {
    get.mockResolvedValue({ data: settings('de-DE') })
    const client = renderProbe()
    await waitFor(() => expect(screen.getByTestId('out')).toHaveTextContent('1.234.567,89 €'))
    act(() => void client.setQueryData(FORMAT_SETTINGS_KEY, settings('en-US', 7)))
    await waitFor(() =>
      expect(screen.getByTestId('out')).toHaveTextContent('€1,234,567.89 | 3/4/26 | 7'),
    )
  })

  it('ignores a stored locale the browser cannot use', async () => {
    get.mockResolvedValue({ data: settings('not a locale') })
    renderProbe()
    await waitFor(() => expect(screen.getByTestId('out')).toHaveTextContent('| 1'))
    expect(screen.getByTestId('out').textContent).toContain(formatMoney(123456789, 'EUR', 2))
  })
})
