import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { BookGate } from './BookGate'
import { setRekeyDone } from './useBook'

const REGISTER = 'REGISTER'

const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))
vi.mock('../importer/useImport', () => ({ useImportEvents: () => false }))

afterEach(() => act(() => setRekeyDone(null)))

it('says on the unlock screen that a plain copy was left, for a book that did not open again', async () => {
  get.mockResolvedValue({ data: { state: 'LOCKED', encrypted: true, secretsAllowed: true } })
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
  expect(await screen.findByRole('button', { name: 'Unlock' })).toBeInTheDocument()
  expect(screen.queryByText(/an unencrypted copy of it could not be deleted/)).toBeNull()

  act(() => setRekeyDone('failedCopyLeft'))

  expect(screen.getByText(/an unencrypted copy of it could not be deleted/)).toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Unlock' })).toBeInTheDocument()
})
