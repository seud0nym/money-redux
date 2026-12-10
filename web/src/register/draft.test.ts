import { emptyDraft, toSave } from './draft'
import type { EntryContext } from './draft'

const UUID7 = /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/

const ctx: EntryContext = {
  accountUid: 'a-canary',
  currency: 'USD',
  locale: 'en-US',
  currencyOf: () => 'USD',
  transferLabel: (u) => u,
  pathSeparator: ':',
}

function filled(date = '2024-02-29') {
  const d = emptyDraft(date)
  d.amount = '-5.00'
  return d
}

describe('draft uid for an idempotent create', () => {
  it('emptyDraft sets a fresh UUIDv7 newUid each time', () => {
    const a = emptyDraft('2024-02-29')
    const b = emptyDraft('2024-02-29')
    expect(a.newUid).toMatch(UUID7)
    expect(b.newUid).toMatch(UUID7)
    expect(a.newUid).not.toBe(b.newUid)
  })

  it('toSave sends the draft newUid as input.uid for a new transaction', () => {
    const d = filled()
    const save = toSave(d, ctx)
    expect(save.uid).toBeUndefined()
    expect((save.input as { uid?: unknown }).uid).toBe(d.newUid)
  })

  it('toSave twice from the same draft sends the same uid', () => {
    const d = filled()
    expect((toSave(d, ctx).input as { uid?: unknown }).uid).toBe(
      (toSave(d, ctx).input as { uid?: unknown }).uid,
    )
  })

  it('toSave sends uid null when editing', () => {
    const d = { ...filled(), uid: 't-canary', version: 7 }
    const save = toSave(d, ctx)
    expect(save.uid).toBe('t-canary')
    expect((save.input as { uid?: unknown }).uid).toBeNull()
  })
})
