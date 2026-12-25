import { arrange, move } from './panelChoice'

// Synthetic data only.
const known = ['favourites', 'bills', 'forecast']
const entry = (id: string, collapsed = false, hidden = false) => ({ id, collapsed, hidden })
const ids = (list: { id: string }[]) => list.map((p) => p.id)

describe('arranging the panels', () => {
  it('shows every known panel open, in default order, when nothing is stored', () => {
    expect(arrange([], known)).toEqual(known.map((id) => entry(id)))
  })

  it('keeps the stored order and flags', () => {
    const stored = [entry('forecast', true), entry('favourites', false, true), entry('bills')]
    expect(arrange(stored, known)).toEqual(stored)
  })

  it('drops a stored panel the app does not know and appends the ones not stored', () => {
    const stored = [entry('canary-gone', true, true), entry('forecast', true, true)]
    expect(arrange(stored, known)).toEqual([
      entry('forecast', true, true),
      entry('favourites'),
      entry('bills'),
    ])
  })
})

describe('moving a panel', () => {
  const list = [entry('favourites'), entry('bills', true), entry('forecast', false, true)]

  it('moves a panel one place up or down, with its flags, leaving the input alone', () => {
    expect(move(list, 'bills', -1)).toEqual([list[1], list[0], list[2]])
    expect(move(list, 'bills', 1)).toEqual([list[0], list[2], list[1]])
    expect(ids(list)).toEqual(known)
  })

  it('changes nothing at either end', () => {
    expect(move(list, 'favourites', -1)).toEqual(list)
    expect(move(list, 'forecast', 1)).toEqual(list)
  })
})
