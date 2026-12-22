import { allocationOption } from './AllocationChart'

// Synthetic data only.
const slices = [
  { name: '<b>CANARY</b>', cents: 300, color: '#000001' },
  { name: 'Canary Two', cents: 100, color: '#000002' },
]
const money = (cents: number) => `${cents}c`

describe('allocation chart option', () => {
  it('has one pie slice for each entry, in its colour', () => {
    expect(allocationOption(slices, money, false).series[0].data).toEqual([
      { name: '<b>CANARY</b>', value: 300, itemStyle: { color: '#000001' } },
      { name: 'Canary Two', value: 100, itemStyle: { color: '#000002' } },
    ])
  })

  it('escapes the name in the tooltip and formats the value', () => {
    const { formatter } = allocationOption(slices, money, false).tooltip
    expect(formatter({ name: '<b>CANARY</b>', value: 300 })).toBe(
      '&#60;b&#62;CANARY&#60;/b&#62;: 300c',
    )
  })
})
