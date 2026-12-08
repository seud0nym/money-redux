import { dayBefore, formatDate } from './date'

describe('formatDate', () => {
  it('formats a calendar date by locale', () => {
    expect(formatDate('2024-03-05', 'en-US')).toBe('3/5/24')
    expect(formatDate('2024-03-05', 'en-GB')).toBe('05/03/2024')
  })

  it('does not shift the date by the local time zone', () => {
    expect(formatDate('2024-01-01', 'en-US')).toBe('1/1/24')
    expect(formatDate('2024-12-31', 'en-US')).toBe('12/31/24')
  })
})

describe('dayBefore', () => {
  it('steps back one day within a month', () => {
    expect(dayBefore('2024-03-15')).toBe('2024-03-14')
  })

  it('crosses a month end, including a leap day', () => {
    expect(dayBefore('2024-03-01')).toBe('2024-02-29')
    expect(dayBefore('2023-03-01')).toBe('2023-02-28')
  })

  it('crosses a year end', () => {
    expect(dayBefore('2025-01-01')).toBe('2024-12-31')
  })
})
