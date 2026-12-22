import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { PayeesPage } from './PayeesPage'

// Synthetic data only.
type Options = {
  params?: { path?: { uid?: string }; query?: Record<string, unknown> }
  body?: unknown
}

const get = vi.fn()
const post = vi.fn()
const put = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...args: unknown[]) => get(...args),
    POST: (...args: unknown[]) => post(...args),
    PUT: (...args: unknown[]) => put(...args),
  },
}))

const item = (uid: string, name: string, hidden = false) => ({
  uid,
  name,
  hidden,
  defaultCategoryUid: null,
  matchedAlias: null,
})

const PAYEES = [item('p-1', 'Canary Alpha'), item('p-2', 'Canary Beta')]
const HIDDEN = item('p-3', 'Canary Gone', true)

const detail = (uid: string) => ({
  uid,
  name: [...PAYEES, HIDDEN].find((p) => p.uid === uid)?.name ?? 'Canary Other',
  hidden: uid === HIDDEN.uid,
  defaultCategoryUid: 'c-1',
  notes: 'Canary note',
  aliases: [{ matchType: 'exact', pattern: 'CANARY ALIAS', priority: 4 }],
  version: 7,
})

const CATEGORIES = [
  { uid: 'c-1', name: 'Canary Food', path: ['Canary Food'], kind: 'expense' },
  { uid: 'c-2', name: 'Canary Pay', path: ['Canary Pay'], kind: 'income' },
].map((c) => ({ ...c, parentUid: null, depth: 0, hidden: false }))

function serve(payees: (query: Record<string, unknown>) => unknown[]) {
  get.mockImplementation(async (path: string, options?: Options) => {
    const query = options?.params?.query ?? {}
    if (path === '/api/payees/{uid}')
      return { data: detail(options!.params!.path!.uid!), error: undefined }
    if (path === '/api/categories') return { data: { categories: CATEGORIES }, error: undefined }
    return { data: { payees: payees(query) }, error: undefined }
  })
}

const listQueries = () =>
  get.mock.calls.filter((c) => c[0] === '/api/payees').map((c) => (c[1] as Options).params!.query!)

function renderPage() {
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <PayeesPage />
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

async function openDialog(button: string) {
  await userEvent.click(await screen.findByRole('button', { name: button }))
  return screen.findByRole('dialog')
}

/** The edit form, once the payee's detail has filled it. */
async function openEditor() {
  const dialog = await openDialog('Edit Canary Alpha')
  await within(dialog).findByDisplayValue('CANARY ALIAS')
  await within(dialog).findByRole('option', { name: 'Canary Food' })
  return dialog
}

describe('payees page', () => {
  beforeEach(() => {
    for (const m of [get, post, put]) m.mockReset()
    serve((q) => (q.includeHidden ? [...PAYEES, HIDDEN] : PAYEES))
    put.mockResolvedValue({ data: detail('p-1'), error: undefined })
    post.mockResolvedValue({ data: detail('p-2'), error: undefined })
  })

  it('lists visible payees, a page of 200 at a time', async () => {
    renderPage()
    expect(screen.getByRole('heading', { name: 'Payees' })).toBeInTheDocument()
    expect(await screen.findByText('Canary Alpha')).toBeInTheDocument()
    expect(screen.queryByText('Canary Gone')).not.toBeInTheDocument()
    expect(listQueries()[0]).toMatchObject({ limit: 200, offset: 0 })
    expect(screen.queryByRole('button', { name: 'Show more' })).not.toBeInTheDocument()
  })

  it('shows no rows and no further page when there are no payees', async () => {
    serve(() => [])
    renderPage()
    await waitFor(() => expect(get).toHaveBeenCalled())
    expect(screen.queryByRole('button', { name: /^Edit / })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Show more' })).not.toBeInTheDocument()
  })

  it('fetches the next page on Show more', async () => {
    const first = Array.from({ length: 200 }, (_, i) => item(`n-${i}`, `Canary ${1000 + i}`))
    serve((q) => (q.offset === 200 ? [item('z', 'Canary Last')] : first))
    renderPage()
    await screen.findByText('Canary 1000')
    await userEvent.click(screen.getByText('Show more').closest('button')!)
    expect(await screen.findByText('Canary Last')).toBeInTheDocument()
    expect(screen.getByText('Canary 1000')).toBeInTheDocument()
    expect(listQueries().at(-1)).toMatchObject({ limit: 200, offset: 200 })
    expect(screen.queryByText('Show more')).not.toBeInTheDocument()
  }, 20_000)

  it('sends the search text', async () => {
    renderPage()
    await screen.findByText('Canary Alpha')
    await userEvent.type(screen.getByLabelText('Search'), 'Canary Al')
    await waitFor(() => expect(listQueries().at(-1)).toMatchObject({ q: 'Canary Al', offset: 0 }))
  })

  it('shows hidden payees with a badge when asked', async () => {
    renderPage()
    await screen.findByText('Canary Alpha')
    await userEvent.click(screen.getByRole('switch', { name: 'Show hidden' }))
    expect(await screen.findByText('Canary Gone')).toBeInTheDocument()
    expect(screen.getByText('Hidden')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Unhide Canary Gone' })).toBeInTheDocument()
    expect(listQueries().at(-1)).toMatchObject({ includeHidden: true })
  })

  it('hides a payee by sending back its detail with the flag flipped', async () => {
    renderPage()
    await userEvent.click(await screen.findByRole('button', { name: 'Hide Canary Alpha' }))
    await waitFor(() => expect(put).toHaveBeenCalled())
    expect(put.mock.calls[0][0]).toBe('/api/payees/{uid}')
    expect(put.mock.calls[0][1].params).toEqual({ path: { uid: 'p-1' }, query: { version: 7 } })
    expect(put.mock.calls[0][1].body).toEqual({
      name: 'Canary Alpha',
      hidden: true,
      defaultCategoryUid: 'c-1',
      notes: 'Canary note',
      aliases: [{ matchType: 'exact', pattern: 'CANARY ALIAS', priority: 4 }],
    })
  })

  it('saves the edited fields, keeping alias priority and giving new aliases priority 0', async () => {
    renderPage()
    const dialog = await openEditor()
    await userEvent.clear(within(dialog).getByLabelText('Name'))
    await userEvent.type(within(dialog).getByLabelText('Name'), 'Canary Renamed')
    await userEvent.selectOptions(within(dialog).getByLabelText('Default category'), '')
    await userEvent.clear(within(dialog).getByLabelText('Notes'))
    await userEvent.type(within(dialog).getByLabelText('Notes'), 'Canary new note')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Add alias' }))
    expect(within(dialog).getByLabelText('Match type, alias 2')).toHaveValue('contains')
    await userEvent.type(within(dialog).getByLabelText('Alias 2'), 'CANARY SECOND')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(put).toHaveBeenCalled())
    expect(put.mock.calls[0][1].params).toEqual({ path: { uid: 'p-1' }, query: { version: 7 } })
    expect(put.mock.calls[0][1].body).toEqual({
      name: 'Canary Renamed',
      hidden: false,
      defaultCategoryUid: null,
      notes: 'Canary new note',
      aliases: [
        { matchType: 'exact', pattern: 'CANARY ALIAS', priority: 4 },
        { matchType: 'contains', pattern: 'CANARY SECOND', priority: 0 },
      ],
    })
  })

  it('groups the default category choices by kind', async () => {
    renderPage()
    const dialog = await openEditor()
    expect(
      within(within(dialog).getByRole('group', { name: 'Income' })).getByRole('option'),
    ).toHaveTextContent('Canary Pay')
  })

  it('removes an alias', async () => {
    renderPage()
    const dialog = await openEditor()
    await userEvent.click(within(dialog).getByRole('button', { name: 'Remove alias 1' }))
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(put).toHaveBeenCalled())
    expect(put.mock.calls[0][1].body).toMatchObject({ aliases: [] })
  })

  it.each(['Name', 'Alias 1'])('does not send a blank %s', async (label) => {
    renderPage()
    const dialog = await openEditor()
    await userEvent.clear(within(dialog).getByLabelText(label))
    await userEvent.type(within(dialog).getByLabelText(label), '   ')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    expect(await within(dialog).findByText('Enter a value.')).toBeInTheDocument()
    expect(put).not.toHaveBeenCalled()
  })

  it('says when the payee was changed elsewhere', async () => {
    put.mockResolvedValue({ data: undefined, error: { code: 'STALE', params: {} } })
    renderPage()
    const dialog = await openEditor()
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    expect(
      await within(dialog).findByText(
        'This was changed elsewhere after it was opened. Close this and open it again.',
      ),
    ).toBeInTheDocument()
  })

  it('marks the alias another payee already uses', async () => {
    put.mockResolvedValue({
      data: undefined,
      error: { code: 'CONFLICT', params: { field: 'aliases[0].pattern' } },
    })
    renderPage()
    const dialog = await openEditor()
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    await within(dialog).findByText('Another alias already uses this text.')
    expect(within(dialog).getByLabelText('Alias 1')).toHaveAccessibleDescription(
      'Another alias already uses this text.',
    )
  })

  async function chooseMerge() {
    const dialog = await openDialog('Merge Canary Alpha')
    expect(within(dialog).getByLabelText('Find payee')).toBeInTheDocument()
    await within(dialog).findByRole('option', { name: 'Canary Beta' })
    const into = within(dialog).getByLabelText('Merge into')
    expect(within(into).queryByRole('option', { name: 'Canary Alpha' })).not.toBeInTheDocument()
    expect(within(into).getByRole('option', { name: 'Canary Gone' })).toBeInTheDocument()
    await userEvent.selectOptions(into, 'p-2')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Continue' }))
    expect(await screen.findByText('Merge “Canary Alpha” into “Canary Beta”?')).toBeInTheDocument()
  }

  it('merges only after confirmation, with the version read', async () => {
    renderPage()
    await chooseMerge()
    expect(post).not.toHaveBeenCalled()
    await userEvent.click(screen.getByRole('button', { name: 'Merge' }))
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1))
    expect(post.mock.calls[0][0]).toBe('/api/payees/{uid}/merge')
    expect(post.mock.calls[0][1]).toMatchObject({
      params: { path: { uid: 'p-1' }, query: { version: 7 } },
      body: { intoUid: 'p-2' },
    })
  })

  it('does not merge when the confirmation is cancelled', async () => {
    renderPage()
    await chooseMerge()
    await userEvent.click(screen.getByRole('button', { name: 'Cancel' }))
    expect(post).not.toHaveBeenCalled()
  })
})
