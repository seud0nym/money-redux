import { MantineProvider, Title } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter, Route, Routes, useParams } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { AccountSwitcher } from './AccountSwitcher'

// Synthetic data only.
function acct(
  uid: string,
  name: string,
  kind = 'bank',
  groupUid: string | null = 'g-1',
  over: { closed?: boolean; valueOnly?: boolean; linkedCashOf?: string[] } = {},
) {
  return {
    uid,
    name,
    kind,
    groupUid,
    currency: 'USD',
    closed: false,
    valueOnly: false,
    linkedCashOf: [] as string[],
    ...over,
  }
}

const body = {
  groups: [
    { uid: 'g-1', name: 'Everyday', sortOrder: 1 },
    { uid: 'g-2', name: 'Investing', sortOrder: 2 },
    { uid: 'g-3', name: 'Shut group', sortOrder: 3 },
  ],
  accounts: [
    acct('a-5', 'Canary Card', 'credit_card', null),
    acct('a-6', 'Canary Wallet', 'cash', 'g-gone'),
    acct('i-1', 'Canary Shares', 'investment', 'g-2'),
    acct('c-1', 'Canary Linked Cash', 'bank', 'g-2', { linkedCashOf: ['i-1'] }),
    acct('a-1', 'Canary Cheque'),
    acct('a-2', 'Canary Saver'),
    acct('a-4', 'Canary Old', 'bank', 'g-1', { closed: true }),
    acct('a-7', 'Canary Shut', 'bank', 'g-3', { closed: true }),
  ],
}

const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))

function Page() {
  const { uid = '' } = useParams()
  const name = body.accounts.find((a) => a.uid === uid)?.name ?? ''
  return (
    <>
      <Title order={1}>
        <AccountSwitcher uid={uid} name={name} />
      </Title>
      <output data-testid="uid">{uid}</output>
    </>
  )
}

function renderAt(uid = 'a-1') {
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n('en-US')}>
        <QueryClientProvider client={client}>
          <MemoryRouter initialEntries={[`/accounts/${uid}`]}>
            <Routes>
              <Route path="/accounts/:uid" element={<Page />} />
            </Routes>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  return client
}

beforeEach(() => {
  get.mockReset()
  get.mockResolvedValue({ data: body, error: undefined })
})

async function open(name = 'Canary Cheque') {
  await userEvent.click(await screen.findByRole('button', { name }))
  return screen.findByLabelText('Search accounts')
}

const optionNames = () => screen.queryAllByRole('option').map((o) => o.textContent)
const groupNamed = (name: string) => screen.getByRole('group', { name })
const inGroup = (name: string) =>
  within(groupNamed(name))
    .getAllByRole('option')
    .map((o) => o.textContent)
const shownUid = () => screen.getByTestId('uid').textContent

describe('account switcher', () => {
  it('names both the button and the level 1 heading after the account', async () => {
    renderAt()
    expect(await screen.findByRole('button', { name: 'Canary Cheque' })).toBeInTheDocument()
    expect(screen.getByRole('heading', { level: 1, name: 'Canary Cheque' })).toBeInTheDocument()
    expect(screen.queryByRole('listbox')).not.toBeInTheDocument()
  })

  it('opens a focused search over the accounts, grouped as on the Accounts page', async () => {
    renderAt()
    const search = await open()
    await waitFor(() => expect(search).toHaveFocus())
    expect(screen.getByRole('listbox')).toBeInTheDocument()
    const groups = within(screen.getByRole('listbox')).getAllByRole('group')
    const headings = ['Everyday', 'Investing', 'Credit cards', 'Cash']
    expect(groups).toHaveLength(headings.length)
    headings.forEach((name, i) => expect(groups[i]).toBe(groupNamed(name)))
    expect(inGroup('Everyday')).toEqual(['Canary Cheque', 'Canary Saver'])
    expect(inGroup('Investing')).toEqual(['Canary Shares'])
    expect(inGroup('Credit cards')).toEqual(['Canary Card'])
    expect(inGroup('Cash')).toEqual(['Canary Wallet'])
  })

  it('leaves out other closed accounts and counted linked cash', async () => {
    renderAt()
    await open()
    expect(screen.queryByRole('option', { name: /Canary Old/ })).not.toBeInTheDocument()
    expect(screen.queryByRole('option', { name: /Canary Shut/ })).not.toBeInTheDocument()
    expect(screen.queryByRole('option', { name: /Canary Linked Cash/ })).not.toBeInTheDocument()
    expect(screen.queryByText('(closed)')).not.toBeInTheDocument()
  })

  it('lists the closed account being shown, marked closed', async () => {
    renderAt('a-4')
    await open('Canary Old')
    const old = within(groupNamed('Everyday')).getByRole('option', { name: /Canary Old/ })
    expect(old).toHaveTextContent('(closed)')
    expect(screen.getByRole('option', { name: 'Canary Saver' })).not.toHaveTextContent('(closed)')
    expect(screen.queryByRole('option', { name: /Canary Shut/ })).not.toBeInTheDocument()
  })

  it('narrows by name in any case, dropping groups with no match', async () => {
    renderAt()
    await userEvent.type(await open(), 'cAnArY cA')
    expect(optionNames()).toEqual(['Canary Card'])
    expect(groupNamed('Credit cards')).toBeInTheDocument()
    expect(screen.queryByRole('group', { name: 'Everyday' })).not.toBeInTheDocument()
    expect(screen.queryByRole('group', { name: 'Investing' })).not.toBeInTheDocument()
    expect(screen.queryByRole('group', { name: 'Cash' })).not.toBeInTheDocument()
    expect(screen.queryByText('No accounts match.')).not.toBeInTheDocument()
  })

  it('says when no account matches, a group name included', async () => {
    renderAt()
    await userEvent.type(await open(), 'Everyday')
    expect(screen.getByText('No accounts match.')).toBeInTheDocument()
    expect(optionNames()).toEqual([])
    expect(screen.queryByRole('group', { name: 'Everyday' })).not.toBeInTheDocument()
  })

  it('opens the page of the account clicked', async () => {
    renderAt()
    await open()
    await userEvent.click(screen.getByRole('option', { name: 'Canary Card' }))
    expect(shownUid()).toBe('a-5')
    const heading = screen.getByRole('button', { name: 'Canary Card' })
    await waitFor(() => expect(heading).toHaveFocus())
    await waitFor(() => expect(screen.queryByRole('listbox')).not.toBeInTheDocument())
  })

  it('moves with the arrow keys and opens the choice with Enter', async () => {
    renderAt()
    await userEvent.type(await open(), 'Canary S')
    expect(optionNames()).toEqual(['Canary Saver', 'Canary Shares'])
    const selected = () =>
      screen.getAllByRole('option').find((o) => o.hasAttribute('data-combobox-selected'))
        ?.textContent
    await userEvent.keyboard('{ArrowDown}')
    const first = selected()
    await userEvent.keyboard('{ArrowDown}')
    const second = selected()
    expect([first, second].sort()).toEqual(['Canary Saver', 'Canary Shares'])
    await userEvent.keyboard('{Enter}')
    expect(shownUid()).toBe(second === 'Canary Saver' ? 'a-2' : 'i-1')
  })

  it('closes on Escape, returning focus to the button without leaving the page', async () => {
    renderAt()
    const button = await screen.findByRole('button', { name: 'Canary Cheque' })
    button.focus()
    await userEvent.keyboard('{Enter}')
    const search = await screen.findByLabelText('Search accounts')
    await waitFor(() => expect(search).toHaveFocus())
    await userEvent.keyboard('{Escape}')
    await waitFor(() => expect(screen.queryByRole('listbox')).not.toBeInTheDocument())
    await waitFor(() => expect(button).toHaveFocus())
    expect(shownUid()).toBe('a-1')
  })

  it('shows only the name while the accounts are loading', () => {
    get.mockReturnValue(new Promise(() => {}))
    renderAt()
    expect(screen.getByRole('heading', { level: 1, name: 'Canary Cheque' })).toBeInTheDocument()
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
  })

  it('shows only the name when the accounts cannot be loaded', async () => {
    get.mockResolvedValue({ data: undefined, error: {} })
    const client = renderAt()
    await waitFor(() => expect(client.getQueryState(['accounts'])?.status).toBe('error'))
    expect(screen.getByRole('heading', { level: 1, name: 'Canary Cheque' })).toBeInTheDocument()
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
  })
})
