import { newUid } from './uid'

const UUID7 = /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/

/** The 48-bit timestamp a UUIDv7 starts with, in ms. */
function stamp(uid: string): number {
  return parseInt(uid.replace(/-/g, '').slice(0, 12), 16)
}

describe('newUid', () => {
  it('is a lowercase UUIDv7: version 7, variant 10', () => {
    for (let i = 0; i < 50; i++) expect(newUid()).toMatch(UUID7)
  })

  it('starts with the current Unix time in milliseconds', () => {
    const before = Date.now()
    const uid = newUid()
    const after = Date.now()
    expect(stamp(uid)).toBeGreaterThanOrEqual(before)
    expect(stamp(uid)).toBeLessThanOrEqual(after)
  })

  it('takes its time from the clock, so a faked time shows in the first 48 bits', () => {
    vi.useFakeTimers()
    try {
      vi.setSystemTime(new Date('2024-02-29T23:59:59.999Z'))
      expect(stamp(newUid())).toBe(Date.parse('2024-02-29T23:59:59.999Z'))
    } finally {
      vi.useRealTimers()
    }
  })

  it('differs between successive calls, even within one millisecond', () => {
    vi.useFakeTimers()
    try {
      vi.setSystemTime(new Date('2024-01-01T00:00:00.000Z'))
      const seen = new Set<string>()
      for (let i = 0; i < 200; i++) seen.add(newUid())
      expect(seen.size).toBe(200)
    } finally {
      vi.useRealTimers()
    }
  })

  it('gets its random bits from crypto.getRandomValues', () => {
    const spy = vi.spyOn(crypto, 'getRandomValues')
    newUid()
    expect(spy).toHaveBeenCalled()
    spy.mockRestore()
  })
})
