import { vi } from 'vitest'
import { readPage } from './useRegister'

// Synthetic data only.
const get = vi.fn()
vi.mock('../api/client', () => ({ api: { GET: (...args: unknown[]) => get(...args) } }))

function emptyPage() {
  return {
    accountUid: 'a-1',
    currency: 'USD',
    startBalanceCents: 0,
    totalRows: 0,
    firstIndex: 0,
    rows: [],
    prevCursor: null,
    nextCursor: null,
  }
}

describe('readPage', () => {
  beforeEach(() => {
    get.mockReset()
    get.mockResolvedValue({ data: emptyPage(), error: undefined })
  })

  it('links the page before a jump on to the jump, so a refetch keeps the pages after it', async () => {
    const page = await readPage('a-1', {}, { read: 'before', date: '2024-02-10' })
    expect(get).toHaveBeenCalledWith('/api/accounts/{uid}/register', {
      params: {
        path: { uid: 'a-1' },
        query: expect.objectContaining({ to: '2024-02-09', direction: 'backward' }),
      },
    })
    expect(page.next).toEqual({ read: 'from', date: '2024-02-10' })
  })

  it('answers an empty link on from the page before a jump with an empty page', async () => {
    const page = await readPage('a-1', {}, { read: 'from', date: '2024-02-10' })
    expect(get).toHaveBeenCalledTimes(1)
    expect(page.rows).toEqual([])
    expect(page.next).toBeUndefined()
  })

  it('opens at the newest rows when nothing is on or after the date jumped to', async () => {
    await readPage('a-1', {}, { read: 'from', date: '2024-02-10', jump: true })
    expect(get).toHaveBeenCalledTimes(2)
    const query = get.mock.calls[1][1].params.query
    expect(query.direction).toBe('backward')
    expect(query.from).toBeUndefined()
    expect(query.cursor).toBeUndefined()
  })

  it.each([
    { read: 'newest' },
    { read: 'from', date: '2024-02-10', jump: true },
    { read: 'before', date: '2024-02-10' },
    { read: 'cursor', cursor: 'C', direction: 'forward' },
  ] as const)('sends the text with every request of a $read read', async (param) => {
    await readPage('a-1', { from: '2024-01-01', q: 'canary' }, param)
    expect(get).toHaveBeenCalled()
    for (const call of get.mock.calls) expect(call[1].params.query.q).toBe('canary')
  })

  it('passes the cancellation signal to every request', async () => {
    const signal = new AbortController().signal
    await readPage('a-1', {}, { read: 'from', date: '2024-02-10', jump: true }, signal)
    expect(get).toHaveBeenCalledTimes(2)
    for (const call of get.mock.calls) expect(call[1].signal).toBe(signal)
  })
})
