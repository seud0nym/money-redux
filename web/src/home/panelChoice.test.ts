import { readPanelChoice, savePanelChoice } from './panelChoice'

// Synthetic data only.
const KEY = 'money-redux.home.panels'
const open = { collapsed: [], hidden: [] }
const holding = (raw: string | null) => ({ getItem: () => raw })

describe('remembered panel choice', () => {
  it('reads a missing choice as everything open, without failing', () => {
    expect(readPanelChoice(holding(null))).toEqual({ choice: open, failed: false })
  })

  it('reads back what was saved, under its key', () => {
    const stored = new Map<string, string>()
    const choice = { collapsed: ['bills'], hidden: ['favourites'] }
    expect(savePanelChoice(choice, { setItem: (k, v) => void stored.set(k, v) })).toBe(true)
    expect(JSON.parse(stored.get(KEY) ?? '')).toEqual(choice)
    expect(readPanelChoice({ getItem: (k) => stored.get(k) ?? null })).toEqual({
      choice,
      failed: false,
    })
  })

  it.each([
    '',
    'CANARY not json',
    'null',
    '[]',
    '{}',
    '{"collapsed":[]}',
    '{"collapsed":"bills","hidden":[]}',
    '{"collapsed":[],"hidden":[0]}',
  ])('reads %j as everything open and says it failed', (raw) => {
    expect(readPanelChoice(holding(raw))).toEqual({ choice: open, failed: true })
  })

  it('reports storage that cannot be read', () => {
    const blocked = {
      getItem: (): string | null => {
        throw new Error('CANARY blocked')
      },
    }
    expect(readPanelChoice(blocked)).toEqual({ choice: open, failed: true })
  })

  it('reports storage that will not keep the choice', () => {
    const full = {
      setItem: () => {
        throw new Error('CANARY full')
      },
    }
    expect(savePanelChoice(open, full)).toBe(false)
  })
})
