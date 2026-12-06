import { pseudo } from './pseudo'

describe('pseudo', () => {
  it('accents letters, pads, and keeps placeholders', () => {
    const out = pseudo('Hello {{name}}')
    expect(out).toContain('{{name}}')
    expect(out).not.toContain('Hello')
    expect(out.startsWith('[')).toBe(true)
  })
})
