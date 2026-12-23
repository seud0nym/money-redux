import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { BookGate } from './BookGate'
import { applyBookStatus } from './useBook'

const REGISTER = 'REGISTER'

const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))
vi.mock('../importer/useImport', () => ({ useImportEvents: () => false }))

const COPY_LEFT = /An unencrypted copy of this book is still beside it/

it('says on the unlock screen that a plain copy is beside the book, until it is deleted', async () => {
  const locked = { state: 'LOCKED' as const, encrypted: true }
  get.mockResolvedValue({ data: { ...locked, plainCopyLeft: true, secretsAllowed: true } })
  const client = createQueryClient()
  render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={client}>
          <MemoryRouter>
            <BookGate>
              <p>{REGISTER}</p>
            </BookGate>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  expect(await screen.findByRole('button', { name: 'Unlock' })).toBeInTheDocument()
  expect(screen.getByText(COPY_LEFT)).toBeInTheDocument()

  act(() => applyBookStatus(client, { ...locked, plainCopyLeft: false }))

  expect(screen.queryByText(COPY_LEFT)).toBeNull()
  expect(screen.getByRole('button', { name: 'Unlock' })).toBeInTheDocument()
})
