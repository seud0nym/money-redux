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
  beforeEach(() => get.mockResolvedValue({ data: emptyPage(), error: undefined }))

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
})
