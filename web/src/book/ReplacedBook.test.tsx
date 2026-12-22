import { QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { useState } from 'react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { MantineProvider } from '@mantine/core'
import { vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { BookGate } from './BookGate'

const book = vi.hoisted(() => ({ state: {} as Record<string, unknown> }))
vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string) => ({
      data: path === '/api/book/state' ? { ...book.state, secretsAllowed: true } : undefined,
      error: undefined,
    })),
  },
}))

class FakeSocket {
  static last: FakeSocket
  onopen: (() => void) | null = null
  onmessage: ((e: { data: string }) => void) | null = null
  onclose: (() => void) | null = null
  constructor() {
    FakeSocket.last = this
  }
  close() {}
}

function bookIs(state: Record<string, unknown>) {
  book.state = state
  act(() => FakeSocket.last.onmessage?.({ data: JSON.stringify({ type: 'book', ...state }) }))
}

/** A page that copies what it was given into a form, as Settings does. */
function Page() {
  const [text, setText] = useState('')
  return <input data-testid="field" value={text} onChange={(e) => setText(e.target.value)} />
}

const OPEN = { state: 'UNLOCKED', encrypted: false, recoveryKeyPending: false, replacements: 0 }

describe('a window that missed a restore made in another', () => {
  beforeEach(() => vi.stubGlobal('WebSocket', FakeSocket))
  afterEach(() => vi.unstubAllGlobals())

  it('drops the old book’s data and forms once it hears of another book', async () => {
    book.state = OPEN
    const client = createQueryClient()
    render(
      <MantineProvider>
        <I18nextProvider i18n={createI18n('en')}>
          <QueryClientProvider client={client}>
            <MemoryRouter>
              <BookGate>
                <Page />
              </BookGate>
            </MemoryRouter>
          </QueryClientProvider>
        </I18nextProvider>
      </MantineProvider>,
    )
    await userEvent.type(await screen.findByTestId('field'), 'CANARY_OLD_BOOK')
    client.setQueryData(['accounts'], ['CANARY_OLD_BOOK'])

    // The same book again, after a dropped socket: nothing is lost.
    bookIs(OPEN)
    expect(screen.getByTestId('field')).toHaveValue('CANARY_OLD_BOOK')
    expect(client.getQueryData(['accounts'])).toBeDefined()

    bookIs({ ...OPEN, replacements: 1 })
    await waitFor(() => expect(screen.getByTestId('field')).toHaveValue(''))
    expect(client.getQueryData(['accounts'])).toBeUndefined()
  })
})
