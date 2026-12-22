import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { pseudo } from '../i18n/pseudo'
import { FormatSettingsProvider } from '../settings/FormatSettings'
import { AboutPage } from './AboutPage'

const get = vi.hoisted(() => vi.fn())
const webCommit = vi.hoisted(() => vi.fn<() => string>())
vi.mock('../api/client', () => ({ api: { GET: get } }))
vi.mock('./webCommit', () => ({ webCommit }))

// Synthetic data only. The dates sit either side of a year end.
const COMMIT = 'cafe1234'.repeat(5)
const OTHER_COMMIT = 'beef5678'.repeat(5)
const about = {
  version: '9.8.7-CANARY',
  commit: COMMIT,
  commitShort: 'cafe123',
  commitTime: '2031-12-31T23:59:00+00:00',
  buildTime: '2032-01-01T00:01:00+00:00',
  dirty: false,
  mode: 'standalone',
  schemaVersion: 4071 as number | null,
  sqliteVersion: '3.99.99-CANARY',
  javaVersion: '99.0.7-CANARY',
}

/** The locale the settings endpoint returns; only read when a test renders the settings provider. */
let storedLocale = 'de-DE'

function serve(overrides: Partial<typeof about> = {}) {
  get.mockImplementation(async (path: string) =>
    path === '/api/settings'
      ? { data: { locale: storedLocale, fyStartMonth: 1, fyStartDay: 1, firstDayOfWeek: 1 } }
      : { data: { ...about, ...overrides } },
  )
}

function renderPage({ lng = 'en', withSettings = false } = {}) {
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n(lng)}>
        <QueryClientProvider client={client}>
          {withSettings ? (
            <FormatSettingsProvider>
              <AboutPage />
            </FormatSettingsProvider>
          ) : (
            <AboutPage />
          )}
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

/** A date as the page should show it, with whitespace collapsed as the text queries do. */
const shown = (iso: string, locale?: string) =>
  new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'short' })
    .format(new Date(iso))
    .replace(/\s+/g, ' ')

const copiedText = (web: string, dirty: 'yes' | 'no', schema: string) =>
  [
    'money-redux',
    'Version: 9.8.7-CANARY',
    `Commit: ${COMMIT}`,
    `Web commit: ${web}`,
    'Commit date: 2031-12-31T23:59:00+00:00',
    'Build date: 2032-01-01T00:01:00+00:00',
    `Uncommitted changes: ${dirty}`,
    'Mode: standalone',
    `Database schema: ${schema}`,
    'SQLite: 3.99.99-CANARY',
    'Java: 99.0.7-CANARY',
  ].join('\n')

/** Clicks the copy button and returns what reached the (stubbed) clipboard. */
async function copy(button = 'Copy details') {
  const user = userEvent.setup()
  const writeText = vi.spyOn(navigator.clipboard, 'writeText')
  await user.click(await screen.findByRole('button', { name: button }))
  expect(writeText).toHaveBeenCalledTimes(1)
  return writeText.mock.calls[0][0].trimEnd()
}

describe('AboutPage', () => {
  beforeEach(() => {
    storedLocale = 'de-DE'
    webCommit.mockReturnValue(COMMIT)
    serve()
  })
  afterEach(() => {
    get.mockReset()
    webCommit.mockReset()
    vi.restoreAllMocks()
  })

  it('shows the version, commit, dates, mode and runtime versions under their labels', async () => {
    renderPage()
    expect(await screen.findByText('9.8.7-CANARY')).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: 'About' })).toBeInTheDocument()
    for (const label of [
      'Version',
      'Commit',
      'Commit date',
      'Build date',
      'Mode',
      'Database schema',
      'SQLite',
      'Java',
    ]) {
      expect(screen.getByText(label)).toBeInTheDocument()
    }
    for (const value of [
      'cafe123',
      shown(about.commitTime),
      shown(about.buildTime),
      'Standalone',
      '4071',
      '3.99.99-CANARY',
      '99.0.7-CANARY',
    ]) {
      expect(screen.getByText(value)).toBeInTheDocument()
    }
    expect(get.mock.calls.map((call) => call[0])).toContain('/api/about')
  })

  it('shows the short commit with the full commit as its hover title', async () => {
    renderPage()
    const short = await screen.findByText('cafe123')
    expect(short.closest('[title]')).toHaveAttribute('title', COMMIT)
    expect(screen.queryByText(COMMIT)).not.toBeInTheDocument()
  })

  it('shows server mode as Server', async () => {
    serve({ mode: 'server' })
    renderPage()
    expect(await screen.findByText('Server')).toBeInTheDocument()
    expect(screen.queryByText('Standalone')).not.toBeInTheDocument()
  })

  it('formats both dates in the stored user locale', async () => {
    renderPage({ withSettings: true })
    expect(await screen.findByText(shown(about.commitTime, 'de-DE'))).toBeInTheDocument()
    expect(screen.getByText(shown(about.buildTime, 'de-DE'))).toBeInTheDocument()
  })

  it('shows Unknown for unknown dates and schema version', async () => {
    serve({ commitTime: 'unknown', buildTime: 'unknown', schemaVersion: null })
    renderPage()
    await screen.findByText('9.8.7-CANARY')
    expect(screen.getAllByText('Unknown')).toHaveLength(3)
    expect(document.body).not.toHaveTextContent('Invalid Date')
  })

  it('shows a schema version of zero as 0, not as unknown', async () => {
    serve({ schemaVersion: 0 })
    renderPage()
    expect(await screen.findByText('0')).toBeInTheDocument()
    expect(screen.queryByText('Unknown')).not.toBeInTheDocument()
  })

  it.each([true, false])('marks uncommitted changes only when dirty is %s', async (dirty) => {
    serve({ dirty })
    renderPage()
    await screen.findByText('9.8.7-CANARY')
    expect(screen.queryAllByText('Built from uncommitted changes')).toHaveLength(dirty ? 1 : 0)
  })

  it('says the window is out of date and to reload when the web commit differs', async () => {
    webCommit.mockReturnValue(OTHER_COMMIT)
    renderPage()
    await screen.findByText('9.8.7-CANARY')
    expect(document.body).toHaveTextContent(/out of date/i)
    expect(document.body).toHaveTextContent(/reload/i)
  })

  it.each([
    ['the commits are equal', COMMIT, COMMIT],
    ['the web commit is unknown', '', COMMIT],
    ['the server commit is unknown', COMMIT, 'unknown'],
    ['both are unknown', '', 'unknown'],
  ])('shows no out-of-date message when %s', async (_case, web, server) => {
    webCommit.mockReturnValue(web)
    serve({ commit: server, commitShort: server === 'unknown' ? 'unknown' : 'cafe123' })
    renderPage()
    await screen.findByText('9.8.7-CANARY')
    expect(document.body).not.toHaveTextContent(/out of date/i)
    expect(document.body).not.toHaveTextContent(/reload/i)
  })

  it('copies exactly the documented block, with raw dates and the full commit', async () => {
    renderPage({ withSettings: true })
    await screen.findByText(shown(about.commitTime, 'de-DE'))
    expect(await copy()).toBe(copiedText(COMMIT, 'no', '4071'))
    expect(await screen.findByText('Copied')).toBeInTheDocument()
  })

  it('copies unknown web commit and schema, and yes for uncommitted changes', async () => {
    webCommit.mockReturnValue('')
    serve({ dirty: true, schemaVersion: null })
    renderPage()
    expect(await copy()).toBe(copiedText('unknown', 'yes', 'unknown'))
  })

  it('translates the labels but copies the same English block under the pseudo-locale', async () => {
    renderPage({ lng: 'pseudo' })
    await screen.findByText('9.8.7-CANARY')
    for (const label of ['About', 'Version', 'Commit date', 'Build date', 'Database schema']) {
      expect(screen.getByText(pseudo(label))).toBeInTheDocument()
    }
    expect(await copy(pseudo('Copy details'))).toBe(copiedText(COMMIT, 'no', '4071'))
  })

  it.each(['the write is refused', 'there is no clipboard'])(
    'shows the text to copy by hand when %s',
    async (failure) => {
      const user = userEvent.setup()
      if (failure === 'there is no clipboard') {
        // As on plain HTTP, where browsers leave navigator.clipboard out altogether.
        Reflect.deleteProperty(navigator, 'clipboard')
      } else {
        vi.spyOn(navigator.clipboard, 'writeText').mockRejectedValue(new Error('canary refusal'))
      }
      renderPage()
      await user.click(await screen.findByRole('button', { name: 'Copy details' }))
      await waitFor(() => expect(document.body).toHaveTextContent(/could not be copied/i))
      const lines = copiedText(COMMIT, 'no', '4071')
      const blocks = screen.getAllByText(
        (_, element) =>
          (element instanceof HTMLTextAreaElement
            ? element.value
            : element?.textContent
          )?.trimEnd() === lines,
        { ignore: 'script, style' },
      )
      expect(blocks.length).toBeGreaterThan(0)
      expect(screen.queryByText('Copied')).not.toBeInTheDocument()
      expect(document.body).not.toHaveTextContent('canary refusal')
    },
  )

  it('links to the source repository and names the licence', async () => {
    renderPage()
    await screen.findByText('9.8.7-CANARY')
    expect(
      screen
        .getAllByRole('link')
        .some((a) => a.getAttribute('href') === 'https://github.com/seud0nym/money-redux'),
    ).toBe(true)
    expect(document.body).toHaveTextContent('MIT License')
  })

  it('shows a loading indicator until the details arrive', () => {
    get.mockReturnValue(new Promise(() => {}))
    renderPage()
    expect(screen.getByLabelText(/loading/i)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Copy details' })).not.toBeInTheDocument()
  })

  it.each([
    ['NOT_FOUND', 'Not found: it may have been deleted.'],
    ['CANARY_CODE', 'Something went wrong. Try again.'],
  ])('shows the catalogue text for a %s error, never the server text', async (code, text) => {
    get.mockResolvedValue({ error: { code, params: {}, message: 'canary server text' } })
    renderPage()
    expect(await screen.findByRole('alert')).toHaveTextContent(text)
    expect(document.body).not.toHaveTextContent('canary server text')
    expect(screen.queryByRole('button', { name: 'Copy details' })).not.toBeInTheDocument()
  })
})
