import type { EntryContext } from './draft'
import type { TxnDetail, TxnInput } from './useEntry'
import type { RegisterRow } from './useRegister'

/** What the user can mark a transaction as. Only balancing the account reconciles one (D22). */
export type Mark = 'uncleared' | 'cleared' | 'void'

/** The state a register row shows: void whatever its cleared state is. */
export function stateOf({ voided, clearedState }: RegisterRow): Mark | 'reconciled' {
  if (voided) return 'void'
  return clearedState === 'cleared' || clearedState === 'reconciled' ? clearedState : 'uncleared'
}

/** The request that marks a transaction and changes nothing else of it. */
export function markedInput(t: TxnDetail, mark: Mark, ctx: EntryContext): TxnInput {
  return {
    uid: null,
    postedOn: t.postedOn ?? '',
    number: t.number ?? null,
    payeeUid: t.payeeUid ?? null,
    newPayeeName: null,
    memo: t.memo ?? null,
    amountCents: t.amountCents,
    currencyCode: ctx.currency,
    // A void transaction keeps its cleared state.
    clearedState: mark === 'void' ? (t.clearedState as TxnInput['clearedState']) : mark,
    voided: mark === 'void',
    // Classifications left out are kept.
    splits: (t.splits ?? []).map((s) => {
      const other = s.transferAccountUid ? ctx.currencyOf(s.transferAccountUid) : undefined
      const foreign = other !== undefined && other !== ctx.currency
      return {
        uid: s.uid ?? null,
        amountCents: s.amountCents,
        categoryUid: s.categoryUid ?? null,
        memo: s.memo ?? null,
        transferAccountUid: s.transferAccountUid ?? null,
        transferAmountCents: foreign ? (s.transferAmountCents ?? null) : null,
        transferCurrencyCode: foreign ? other : null,
      }
    }),
  }
}
