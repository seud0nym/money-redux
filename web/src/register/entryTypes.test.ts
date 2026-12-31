import { directionOf, shownBalance, typeByLetter, typeNames } from './entryTypes'

describe('typeByLetter', () => {
  const names = { out: 'Écrit', in: 'Entrée', transfer: 'Virement' }

  it('goes round the names of one letter, whatever its case or accent', () => {
    expect(typeByLetter('e', 'transfer', names, 'fr')).toBe('out')
    expect(typeByLetter('E', 'out', names, 'fr')).toBe('in')
    expect(typeByLetter('é', 'in', names, 'fr')).toBe('out')
  })

  it('stays on the only name of its letter, and finds none for another', () => {
    expect(typeByLetter('v', 'transfer', names, 'fr')).toBe('transfer')
    expect(typeByLetter('p', 'out', names, 'fr')).toBeUndefined()
  })
})

it('a loan has no types', () => {
  expect(typeNames('loan')).toBeUndefined()
})

it('an amount of nothing goes out', () => {
  expect([-1, 0, 1].map(directionOf)).toEqual(['out', 'out', 'in'])
})

it('only what is owed on a loan is shown without a sign', () => {
  expect([-500, 0, 500].map((cents) => shownBalance('loan', cents))).toEqual([500, 0, -500])
  expect(shownBalance('liability', -500)).toBe(-500)
})
