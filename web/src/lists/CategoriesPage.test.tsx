import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import en from '../i18n/en.json'
import { CategoriesPage } from './CategoriesPage'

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

const category = (uid: string, path: string[], kind = 'expense', hidden = false) => ({
  uid,
  name: path.at(-1)!,
  path,
  kind,
  hidden,
  depth: path.length - 1,
  parentUid: null as string | null,
})

const ALL = [
  category('c-1', ['Canary Food']),
  { ...category('c-2', ['Canary Food', 'Canary Groceries']), parentUid: 'c-1' },
  {
    ...category('c-3', ['Canary Food', 'Canary Groceries', 'Canary Fruit']),
    parentUid: 'c-2',
  },
  category('c-4', ['Canary Old'], 'expense', true),
  category('c-5', ['Canary Travel']),
  category('c-6', ['Canary Wages'], 'income'),
]

function serve(categories: (query: Record<string, unknown>) => unknown[]) {
  get.mockImplementation(async (path: string, options?: Options) => {
    if (path === '/api/categories/{uid}') {
      const found = ALL.find((c) => c.uid === options!.params!.path!.uid)!
      return { data: { ...found, version: 7 }, error: undefined }
    }
    const query = options?.params?.query ?? {}
    return { data: { categories: categories(query) }, error: undefined }
  })
}

const listQueries = () =>
  get.mock.calls
    .filter((c) => c[0] === '/api/categories')
    .map((c) => (c[1] as Options).params!.query!)

let client: ReturnType<typeof createQueryClient>

function renderPage() {
  client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  return render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <CategoriesPage />
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

async function openDialog(button: string) {
  await userEvent.click(await screen.findByRole('button', { name: button }))
  return screen.findByRole('dialog')
}

const editLabels = (section: string) =>
  within(screen.getByLabelText(section))
    .queryAllByRole('button', { name: /^Edit / })
    .map((b) => b.getAttribute('aria-label'))

describe('categories page', () => {
  beforeEach(() => {
    for (const m of [get, post, put]) m.mockReset()
    serve((q) => ALL.filter((c) => q.includeHidden || !c.hidden))
    put.mockResolvedValue({ data: { ...ALL[0], version: 8 }, error: undefined })
    post.mockResolvedValue({ data: { ...ALL[4], version: 8 }, error: undefined })
  })

  it('lists expense and income categories apart, in path order', async () => {
    renderPage()
    expect(screen.getByRole('heading', { name: 'Categories' })).toBeInTheDocument()
    await screen.findByText('Canary Groceries')
    expect(editLabels('Expense')).toEqual([
      'Edit Canary Food',
      'Edit Canary Food : Canary Groceries',
      'Edit Canary Food : Canary Groceries : Canary Fruit',
      'Edit Canary Travel',
    ])
    expect(editLabels('Income')).toEqual(['Edit Canary Wages'])
    expect(listQueries()[0]).toMatchObject({ limit: 200, offset: 0 })
  })

  it('shows no rows when there are no categories', async () => {
    serve(() => [])
    renderPage()
    await waitFor(() => expect(get).toHaveBeenCalled())
    expect(screen.queryByRole('button', { name: /^Edit / })).not.toBeInTheDocument()
  })

  it('fetches every page without being asked', async () => {
    const first = Array.from({ length: 200 }, (_, i) => category(`n-${i}`, [`Canary ${1000 + i}`]))
    serve((q) => (q.offset === 200 ? [category('z', ['Canary Last'])] : first))
    renderPage()
    expect(await screen.findByText('Canary Last', {}, { timeout: 10_000 })).toBeInTheDocument()
    expect(screen.getByText('Canary 1000')).toBeInTheDocument()
    expect(listQueries().map((q) => q.offset)).toEqual([0, 200])
    expect(screen.queryByText('Show more')).not.toBeInTheDocument()
  }, 20_000)

  it('sends the search text and asks for hidden categories', async () => {
    renderPage()
    await screen.findByText('Canary Food')
    expect(screen.queryByText('Canary Old')).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('switch', { name: 'Show hidden' }))
    expect(await screen.findByText('Canary Old')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Unhide Canary Old' })).toBeInTheDocument()
    await userEvent.type(screen.getByLabelText('Search'), 'Canary O')
    await waitFor(() =>
      expect(listQueries().at(-1)).toMatchObject({ q: 'Canary O', includeHidden: true }),
    )
  })

  it('shows the whole path of a subcategory whose parent is hidden', async () => {
    serve(() => ALL.filter((c) => c.uid !== 'c-1'))
    renderPage()
    expect(await screen.findByText('Canary Food : Canary Groceries')).toBeInTheDocument()
    expect(screen.getByText('Canary Fruit')).toBeInTheDocument()
  })

  it('keeps the order the server gives a search', async () => {
    serve((q) => (q.q ? [ALL[4], ALL[0]] : ALL.filter((c) => !c.hidden)))
    renderPage()
    await screen.findByText('Canary Groceries')
    await userEvent.type(screen.getByLabelText('Search'), 'Canary')
    await waitFor(() =>
      expect(editLabels('Expense')).toEqual(['Edit Canary Travel', 'Edit Canary Food']),
    )
  })

  it('hides a category with the version read', async () => {
    renderPage()
    await userEvent.click(await screen.findByRole('button', { name: 'Hide Canary Travel' }))
    await waitFor(() => expect(put).toHaveBeenCalled())
    expect(put.mock.calls[0][0]).toBe('/api/categories/{uid}')
    expect(put.mock.calls[0][1]).toMatchObject({
      params: { path: { uid: 'c-5' }, query: { version: 7 } },
      body: { name: 'Canary Travel', hidden: true },
    })
  })

  async function openEditor() {
    const dialog = await openDialog('Edit Canary Travel')
    await within(dialog).findByDisplayValue('Canary Travel')
    return dialog
  }

  it('renames and hides a category', async () => {
    renderPage()
    const dialog = await openEditor()
    await userEvent.clear(within(dialog).getByLabelText('Name'))
    await userEvent.type(within(dialog).getByLabelText('Name'), 'Canary Trips')
    await userEvent.click(within(dialog).getByRole('switch', { name: 'Hidden' }))
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(put).toHaveBeenCalled())
    expect(put.mock.calls[0][1].params).toEqual({ path: { uid: 'c-5' }, query: { version: 7 } })
    expect(put.mock.calls[0][1].body).toEqual({ name: 'Canary Trips', hidden: true })
  })

  it('keeps what is typed when the category cannot be read again', async () => {
    renderPage()
    const dialog = await openEditor()
    await userEvent.type(within(dialog).getByLabelText('Name'), ' edited')
    get.mockResolvedValue({ data: undefined, error: {} })
    // As after a change made in another window.
    await act(() => client.invalidateQueries())
    expect(await within(dialog).findByRole('alert')).toBeInTheDocument()
    expect(within(dialog).getByLabelText('Name')).toHaveValue('Canary Travel edited')
  })

  it('says when the name is already used', async () => {
    put.mockResolvedValue({
      data: undefined,
      error: { code: 'CONFLICT', params: { field: 'name' } },
    })
    renderPage()
    const dialog = await openEditor()
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save' }))
    expect(
      await within(dialog).findByText('Name would duplicate one that exists.'),
    ).toBeInTheDocument()
  })

  async function chooseMerge() {
    const dialog = await openDialog('Merge Canary Food : Canary Groceries')
    await within(dialog).findByRole('option', { name: /Canary Travel/ })
    const into = within(dialog).getByLabelText('Merge into')
    const values = within(into)
      .getAllByRole<HTMLOptionElement>('option')
      .map((o) => o.value)
      .filter((v) => v !== '')
    // Same kind, hidden included; not itself, its subcategory or an income category.
    expect(values.sort()).toEqual(['c-1', 'c-4', 'c-5'])
    await userEvent.selectOptions(into, 'c-5')
    await userEvent.click(within(dialog).getByRole('button', { name: 'Continue' }))
    expect(
      await screen.findByText('Merge “Canary Food : Canary Groceries” into “Canary Travel”?'),
    ).toBeInTheDocument()
  }

  it('merges only after confirmation, with the version read', async () => {
    renderPage()
    await chooseMerge()
    expect(post).not.toHaveBeenCalled()
    await userEvent.click(screen.getByRole('button', { name: 'Merge' }))
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1))
    expect(post.mock.calls[0][0]).toBe('/api/categories/{uid}/merge')
    expect(post.mock.calls[0][1]).toMatchObject({
      params: { path: { uid: 'c-2' }, query: { version: 7 } },
      body: { intoUid: 'c-5' },
    })
  })

  it('does not merge when the confirmation is cancelled', async () => {
    renderPage()
    await chooseMerge()
    await userEvent.click(screen.getByRole('button', { name: 'Cancel' }))
    expect(post).not.toHaveBeenCalled()
  })

  it('says when a merge would nest categories too deep', async () => {
    post.mockResolvedValue({
      data: undefined,
      error: { code: 'MERGE_TOO_DEEP', params: { field: 'intoUid' } },
    })
    renderPage()
    await chooseMerge()
    await userEvent.click(screen.getByRole('button', { name: 'Merge' }))
    expect(await screen.findByText(en.errors.MERGE_TOO_DEEP)).toBeInTheDocument()
  })

  async function openMove(name: string) {
    const dialog = await openDialog(`Move ${name}`)
    const under = await within(dialog).findByLabelText('Move under')
    const values = within(under)
      .getAllByRole<HTMLOptionElement>('option')
      .map((o) => o.value)
      .filter((v) => v !== '')
    return { dialog, under, values }
  }

  async function moveTo(name: string, target: string) {
    const opened = await openMove(name)
    await userEvent.selectOptions(opened.under, target)
    await userEvent.click(within(opened.dialog).getByRole('button', { name: 'Move' }))
    return opened.dialog
  }

  // Each case: the category, and what it can be moved to.
  it.each([
    // Two levels below it, so only the top level would do, and it is there already.
    ['Canary Food', []],
    // One level below it: under a top-level category of its kind, hidden ones included.
    ['Canary Food : Canary Groceries', ['top', 'c-4', 'c-5']],
    // A leaf: under anything of its kind above the third level but where it is.
    ['Canary Food : Canary Groceries : Canary Fruit', ['top', 'c-1', 'c-4', 'c-5']],
    // At the top level already.
    ['Canary Travel', ['c-1', 'c-2', 'c-4']],
    // The only one of its kind.
    ['Canary Wages', []],
  ])('offers only the targets the server accepts for %s', async (name, expected) => {
    renderPage()
    const { values } = await openMove(name)
    expect([...values].sort()).toEqual([...expected].sort())
  })

  it('does not move while the categories cannot be read again', async () => {
    renderPage()
    const { dialog, under } = await openMove('Canary Travel')
    await userEvent.selectOptions(under, 'c-2')
    get.mockResolvedValue({ data: undefined, error: {} })
    await act(() => client.invalidateQueries())
    expect(await within(dialog).findByRole('button', { name: 'Try again' })).toBeInTheDocument()
    expect(within(dialog).getByRole('button', { name: 'Move' })).toBeDisabled()
  })

  it('moves under another category with the version read', async () => {
    renderPage()
    await moveTo('Canary Travel', 'c-2')
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1))
    expect(post.mock.calls[0][0]).toBe('/api/categories/{uid}/move')
    expect(post.mock.calls[0][1]).toEqual({
      params: { path: { uid: 'c-5' }, query: { version: 7 } },
      body: { parentUid: 'c-2' },
    })
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
  })

  it('moves to the top level', async () => {
    renderPage()
    await moveTo('Canary Food : Canary Groceries', 'top')
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1))
    expect(post.mock.calls[0][1].body).toEqual({ parentUid: null })
  })

  it.each([
    ['MOVE_CYCLE', en.errors.MOVE_CYCLE],
    ['MOVE_KIND_MISMATCH', en.errors.MOVE_KIND_MISMATCH],
    ['MOVE_TOO_DEEP', en.errors.MOVE_TOO_DEEP],
    ['CONFLICT', 'Name would duplicate one that exists.'],
  ])('shows the refusal %s as text', async (code, text) => {
    post.mockResolvedValue({
      data: undefined,
      error: { code, params: { field: code === 'CONFLICT' ? 'name' : 'parentUid' } },
    })
    renderPage()
    const dialog = await moveTo('Canary Travel', 'c-1')
    expect(await within(dialog).findByText(text)).toBeInTheDocument()
  })
})
