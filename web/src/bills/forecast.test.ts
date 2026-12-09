import { addDays, lowPoints } from './forecast'

const day = (on: string, balanceCents: number) => ({ on, balanceCents, items: [] })

describe('lowPoints', () => {
  it('is empty without days and for a flat or rising forecast', () => {
    expect(lowPoints([])).toEqual([])
    expect(lowPoints([day('2030-01-01', 5), day('2030-01-02', 5)])).toEqual([])
    expect(lowPoints([day('2030-01-01', 5), day('2030-01-02', 9)])).toEqual([])
  })

  it('marks each dip that recovers, and the lowest day', () => {
    const days = [
      day('2030-01-01', 1000),
      day('2030-01-02', 400),
      day('2030-01-03', 1400),
      day('2030-01-04', 900),
      day('2030-01-05', 1900),
      day('2030-01-06', -50),
    ]
    expect(lowPoints(days).map((d) => d.on)).toEqual(['2030-01-02', '2030-01-04', '2030-01-06'])
  })

  it('counts a flat stretch once, on its first day', () => {
    const days = [
      day('2030-01-01', 1000),
      day('2030-01-02', 300),
      day('2030-01-03', 300),
      day('2030-01-04', 800),
    ]
    expect(lowPoints(days).map((d) => d.on)).toEqual(['2030-01-02'])
  })

  it('marks the end of a steady decline as the lowest day', () => {
    const days = [day('2030-01-01', 900), day('2030-01-02', 500), day('2030-01-03', 100)]
    expect(lowPoints(days).map((d) => d.on)).toEqual(['2030-01-03'])
  })
})

describe('addDays', () => {
  it('adds calendar days across month and year ends', () => {
    expect(addDays('2030-12-30', 3)).toBe('2031-01-02')
    expect(addDays('2032-02-28', 1)).toBe('2032-02-29')
  })
})
