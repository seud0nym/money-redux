import { MantineProvider } from '@mantine/core'
import { QueryClientProvider } from '@tanstack/react-query'
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { MemoryRouter } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createQueryClient } from '../api/queryClient'
import { createI18n } from '../i18n'
import { BookGate } from './BookGate'
import { takeStillUnlocked } from './stillUnlocked'
import { STILL_UNLOCKED_MS } from './StillUnlockedNotice'

const MESSAGE = 'Your book was still unlocked from a moment ago, so no password was needed.'
const PAGE = 'page'

const book = vi.hoisted(() => ({ state: {} as Record<string, unknown> }))
const post = vi.hoisted(() => vi.fn())
vi.mock('../api/client', () => ({
  api: {
    GET: vi.fn(async (path: string) => ({
      data: path === '/api/book/state' ? { ...book.state, secretsAllowed: true } : undefined,
      error: undefined,
    })),
    POST: post,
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
  close = vi.fn()
}

const wait = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms))

/** As {@link wait}, with the server's regular message, without which the window hides the book. */
async function alive(ms: number) {
  for (let passed = 0; passed < ms; passed += 1000) {
    await wait(Math.min(1000, ms - passed))
    act(() => FakeSocket.last.onmessage?.({ data: '{"type":"alive"}' }))
  }
}

function status(state: 'LOCKED' | 'UNLOCKED', stateNumber: number, encrypted = true) {
  return { state, encrypted, recoveryKeyPending: false, replacements: 0, stateNumber }
}

async function hear(state: ReturnType<typeof status>) {
  book.state = state
  act(() => FakeSocket.last.onmessage?.({ data: JSON.stringify({ type: 'book', ...state }) }))
  await wait(0)
}

async function openWindow(state = status('UNLOCKED', 7), stillUnlocked = true) {
  book.state = state
  render(
    <MantineProvider>
      <I18nextProvider i18n={createI18n('en')}>
        <QueryClientProvider client={createQueryClient()}>
          <MemoryRouter>
            <BookGate stillUnlocked={stillUnlocked}>
              <input aria-label={PAGE} autoFocus />
            </BookGate>
          </MemoryRouter>
        </QueryClientProvider>
      </I18nextProvider>
    </MantineProvider>,
  )
  await wait(0)
  act(() => FakeSocket.last.onopen?.())
  await hear(state)
  await wait(1)
}

const shown = () => screen.queryByText(MESSAGE) !== null

beforeEach(() => {
  vi.useFakeTimers()
  vi.stubGlobal('WebSocket', FakeSocket)
})

afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.unstubAllGlobals()
  post.mockReset()
})

describe('a window launched onto a book still unlocked', () => {
  it('says so in a status region, without taking the focus', async () => {
    await openWindow()

    expect(screen.getByRole('status')).toHaveTextContent(MESSAGE)
    expect(screen.getByRole('textbox', { name: PAGE })).toHaveFocus()
  })

  it.each([
    ['a window that was not so launched', status('UNLOCKED', 7), false],
    ['a plain book', status('UNLOCKED', 7, false), true],
    ['a locked book', status('LOCKED', 7), true],
  ])('says nothing for %s', async (_name, state, marked) => {
    await openWindow(state, marked)

    expect(shown()).toBe(false)
  })

  it('says nothing once the book has been unlocked with the password', async () => {
    await openWindow(status('LOCKED', 7))

    await hear(status('UNLOCKED', 8))

    expect(shown()).toBe(false)
  })

  it('is gone after a lock, and stays gone at the next unlock', async () => {
    await openWindow()

    await hear(status('LOCKED', 8))
    await hear(status('UNLOCKED', 9))

    expect(shown()).toBe(false)
  })

  it('goes away by itself', async () => {
    await openWindow()

    await alive(STILL_UNLOCKED_MS - 1000)
    expect(shown()).toBe(true)
    await alive(1000)
    expect(shown()).toBe(false)
  })

  it('stays while it has the pointer', async () => {
    await openWindow()

    fireEvent.pointerEnter(screen.getByRole('status'))
    await alive(2 * STILL_UNLOCKED_MS)
    expect(shown()).toBe(true)

    fireEvent.pointerLeave(screen.getByRole('status'))
    await alive(STILL_UNLOCKED_MS)
    expect(shown()).toBe(false)
  })

  it('stays while it has the keyboard focus', async () => {
    await openWindow()

    act(() => screen.getByRole('button', { name: 'Lock now' }).focus())
    // Moving within the notice keeps it.
    act(() => screen.getByRole('button', { name: 'Dismiss' }).focus())
    await alive(2 * STILL_UNLOCKED_MS)
    expect(shown()).toBe(true)

    act(() => screen.getByRole('textbox', { name: PAGE }).focus())
    await alive(STILL_UNLOCKED_MS)
    expect(shown()).toBe(false)
  })

  it('can be dismissed', async () => {
    await openWindow()

    fireEvent.click(screen.getByRole('button', { name: 'Dismiss' }))

    expect(shown()).toBe(false)
  })

  it('locks the book from its Lock now button', async () => {
    post.mockResolvedValue({ data: status('LOCKED', 8), error: undefined })
    await openWindow()

    fireEvent.click(screen.getByRole('button', { name: 'Lock now' }))
    await wait(1)

    expect(post).toHaveBeenCalledWith('/api/book/lock')
    expect(screen.queryByRole('textbox', { name: PAGE })).toBeNull()
    expect(shown()).toBe(false)
  })

  it('stays while Lock now is running', async () => {
    post.mockReturnValue(new Promise(() => {}))
    await openWindow()

    fireEvent.click(screen.getByRole('button', { name: 'Lock now' }))
    await alive(2 * STILL_UNLOCKED_MS)

    expect(shown()).toBe(true)
  })

  it('stays, saying why, when Lock now fails', async () => {
    post.mockResolvedValue({ data: undefined, error: { code: 'BOOK_BUSY', params: {} } })
    await openWindow()

    fireEvent.click(screen.getByRole('button', { name: 'Lock now' }))
    await alive(2 * STILL_UNLOCKED_MS)

    expect(shown()).toBe(true)
    const busy = createI18n('en').t('errors.BOOK_BUSY')
    expect(screen.getByRole('status')).toHaveTextContent(busy)
  })
})

describe('the launch mark', () => {
  afterEach(() => window.history.replaceState(null, '', '/'))

  it('is read once and taken off the address, so a reload does not repeat it', () => {
    window.history.replaceState(null, '', '/?stillUnlocked=1&lng=en')

    expect(takeStillUnlocked()).toBe(true)
    expect(window.location.search).toBe('?lng=en')
    expect(takeStillUnlocked()).toBe(false)
  })
})
