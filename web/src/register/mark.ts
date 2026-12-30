import { ApiError } from '../api/errors'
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

/**
 * The request that marks a transaction and changes nothing else of it.
 *
 * @throws ApiError if an amount is too large to have been read exactly: it would be changed
 */
export function markedInput(t: TxnDetail, mark: Mark, ctx: EntryContext): TxnInput {
  const amounts = [t, ...(t.splits ?? [])].map((a) => a.amountCents)
  const others = (t.splits ?? []).map((s) => s.transferAmountCents ?? 0)
  if (![...amounts, ...others].every(Number.isSafeInteger)) {
    throw new ApiError('AMOUNT_INVALID', { field: 'amountCents' })
  }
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

/**
 * A new transaction with the same details as one read, for another account in the same currency:
 * uncleared, so on no statement, and from no bill.
 *
 * @param uid the new transaction's
 * @throws ApiError if an amount is too large to have been read exactly
 */
export function copyInput(t: TxnDetail, uid: string, ctx: EntryContext): TxnInput {
  const input = markedInput(t, 'uncleared', ctx)
  return {
    ...input,
    uid,
    voided: t.voided,
    classifications: valuesOf(t.classifications),
    splits: input.splits.map((s, i) => ({
      ...s,
      uid: null,
      classifications: valuesOf(t.splits?.[i].classifications),
    })),
  }
}

function valuesOf(assigned: TxnDetail['classifications']): TxnInput['classifications'] {
  return (assigned ?? []).map((c) => ({
    classificationUid: c.classificationUid ?? '',
    valueUid: c.valueUid ?? '',
  }))
}
