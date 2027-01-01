import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { BookGate } from './BookGate'

const REGISTER = 'REGISTER'

const get = vi.fn()
const post = vi.fn()
vi.mock('../api/client', () => ({
  api: {
    GET: (...args: unknown[]) => get(...args),
    POST: (...args: unknown[]) => post(...args),
  },
}))
vi.mock('../importer/useImport', () => ({ useImportEvents: () => false }))

function renderGate() {
  render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={createQueryClient()}>
          <MemoryRouter>
            <BookGate>
              <p>{REGISTER}</p>
            </BookGate>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
}

const locked = { state: 'LOCKED', encrypted: false, secretsAllowed: true }

beforeEach(() => {
  get.mockReset()
  post.mockReset()
  get.mockResolvedValue({ data: locked })
})

it('offers to open a plain book again, and asks for no password or recovery key', async () => {
  post.mockResolvedValueOnce({ error: { code: 'INTERNAL_ERROR', params: {} } })
  post.mockResolvedValueOnce({ data: { state: 'UNLOCKED', encrypted: false } })
  renderGate()

  const retry = await screen.findByRole('button', { name: 'Try again' })
  expect(screen.getByRole('heading', { name: 'Your book did not open' })).toBeInTheDocument()
  expect(screen.queryByLabelText('Password')).toBeNull()
  expect(screen.queryByRole('button', { name: 'Unlock' })).toBeNull()
  expect(screen.queryByRole('button', { name: 'Forgot password?' })).toBeNull()

  await userEvent.click(retry)
  expect(await screen.findByRole('alert')).toBeInTheDocument()

  await userEvent.click(retry)
  expect(await screen.findByText(REGISTER)).toBeInTheDocument()
  expect(post).toHaveBeenLastCalledWith('/api/book/reopen')
})

it('still asks an encrypted book for its password', async () => {
  get.mockResolvedValue({ data: { ...locked, encrypted: true } })
  renderGate()

  expect(await screen.findByLabelText('Password')).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Try again' })).toBeNull()
})

it('offers to restore a backup in place of the plain book', async () => {
  renderGate()

  await userEvent.click(await screen.findByRole('button', { name: 'Restore from a backup' }))

  expect(screen.getByRole('heading', { name: 'Restore from a backup' })).toBeInTheDocument()
})
