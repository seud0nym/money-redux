import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { BOOK_STATE_KEY } from '../book/useBook'
import { createI18n } from '../i18n'
import { AccountNumberSettings } from './AccountNumberSettings'

const get = vi.fn()
const put = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...args: unknown[]) => get(...args),
    PUT: (...args: unknown[]) => put(...args),
  },
}))

function show(setting: { keepFull: boolean; accounts: number }, encrypted = false) {
  get.mockResolvedValue({ data: setting })
  const client = createQueryClient()
  client.setDefaultOptions({ queries: { retry: false } })
  client.setQueryData(BOOK_STATE_KEY, { state: 'UNLOCKED', encrypted })
  render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <AccountNumberSettings />
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  return screen.findByLabelText('Keep full account numbers')
}

describe('AccountNumberSettings', () => {
  beforeEach(() => {
    get.mockReset()
    put.mockReset()
  })

  it('is off until turned on, then asks for an import and warns of a book with no password', async () => {
    const box = await show({ keepFull: false, accounts: 0 })
    expect(box).not.toBeChecked()
    expect(screen.queryByText(/not encrypted/)).not.toBeInTheDocument()

    put.mockResolvedValue({ data: { keepFull: true, accounts: 0 } })
    await userEvent.click(box)
    expect(put).toHaveBeenCalledWith('/api/book/account-numbers', { body: { keepFull: true } })
    await waitFor(() => expect(box).toBeChecked())
    expect(screen.getByText(/Import your Money file again/)).toBeInTheDocument()
    expect(screen.getByText(/not encrypted/)).toBeInTheDocument()
  })

  it('does not warn of an encrypted book', async () => {
    expect(await show({ keepFull: true, accounts: 32 }, true)).toBeChecked()
    expect(screen.getByText(/kept for 32 accounts/)).toBeInTheDocument()
    expect(screen.queryByText(/not encrypted/)).not.toBeInTheDocument()
  })

  it('asks before it removes the numbers', async () => {
    const box = await show({ keepFull: true, accounts: 32 })
    await userEvent.click(box)
    await userEvent.click(screen.getByRole('button', { name: 'Keep them' }))
    expect(put).not.toHaveBeenCalled()
    expect(box).toBeChecked()

    put.mockResolvedValue({ data: { keepFull: false, accounts: 0 } })
    await userEvent.click(box)
    await userEvent.click(screen.getByRole('button', { name: 'Remove the full numbers' }))
    expect(put).toHaveBeenCalledWith('/api/book/account-numbers', { body: { keepFull: false } })
    await waitFor(() => expect(box).not.toBeChecked())
    expect(screen.queryByRole('button', { name: 'Keep them' })).not.toBeInTheDocument()
  })
})
