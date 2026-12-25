import { ApiError } from '../api/errors'
import type { components } from '../api/schema'
import { formatAmountInput, parseAmount } from '../lib/amount'
import { NO_TARGET } from '../register/draft'
import type { Target } from '../register/draft'

export type StatementList = components['schemas']['StatementList']
export type StatementSummary = components['schemas']['StatementSummary']
export type StatementDetail = components['schemas']['StatementDetail']
export type StatementEntry = components['schemas']['StatementEntry']
export type StatementInput = components['schemas']['StatementInput']
export type StatementTicks = components['schemas']['StatementTicks']

const RECONCILABLE = new Set(['bank', 'credit_card', 'cash', 'asset', 'liability', 'loan'])

/** Not investment accounts, nor accounts kept by valuation (docs/schema-design.md, D22). */
export function canReconcile(account: { kind?: string; valueOnly?: boolean }): boolean {
  return RECONCILABLE.has(account.kind ?? '') && !account.valueOnly
}

/** A card's balances are typed and shown as its statement prints them: what is owed is positive. */
export function isCard(kind: string | undefined): boolean {
  return kind === 'credit_card'
}

/** Whether interest on this kind of account is normally charged to it, not earned by it. */
export function chargesInterest(kind: string | undefined): boolean {
  return kind === 'credit_card' || kind === 'loan' || kind === 'liability'
}

/** An amount of the API (the ledger's sign) as the statement prints it, and the other way round. */
export function printed(cents: number, card: boolean): number {
  return card && cents !== 0 ? -cents : cents
}

/** Fees or interest as typed. */
export interface EntryDraft {
  amount: string
  /** Blank for the statement's date. */
  postedOn: string
  target: Target
  targetText: string
}

export interface DetailsDraft {
  statementOn: string
  opening: string
  closing: string
  minimum: string
  dueOn: string
  fee: EntryDraft
  interest: EntryDraft
}

/** What turning the details into text, and back, needs to know. */
export interface DetailsContext {
  kind: string | undefined
  currency: string
  digits: number
  locale?: string
}

const emptyEntry = (): EntryDraft => ({
  amount: '',
  postedOn: '',
  target: NO_TARGET,
  targetText: '',
})

/** A new statement's details: today, and the reconciled balance as its opening balance. */
export function newDetails(
  today: string,
  reconciledCents: number,
  ctx: DetailsContext,
): DetailsDraft {
  return {
    statementOn: today,
    opening: formatAmountInput(printed(reconciledCents, isCard(ctx.kind)), ctx.digits, ctx.locale),
    closing: '',
    minimum: '',
    dueOn: '',
    fee: emptyEntry(),
    interest: emptyEntry(),
  }
}

/** Fees are typed as a charge, and interest as charged or earned by the kind of account. */
function entrySign(which: 'fee' | 'interest', kind: string | undefined): 1 | -1 {
  return which === 'fee' || chargesInterest(kind) ? -1 : 1
}

/** An unfinished statement's details, as typed: what the first screen shows of it. */
export function draftFromStatement(
  detail: StatementDetail,
  ctx: DetailsContext,
  pathSeparator: string,
): DetailsDraft {
  const s = detail.statement!
  const card = isCard(ctx.kind)
  const money = (cents: number) => formatAmountInput(cents, ctx.digits, ctx.locale)
  const entry = (which: 'fee' | 'interest', e: StatementEntry | null | undefined): EntryDraft => {
    if (!e) return emptyEntry()
    const row = detail.transactions?.find((r) => r.transaction?.uid === e.transactionUid)
    const label = (row?.transaction?.categoryPath ?? []).join(pathSeparator)
    return {
      amount: money(e.amountCents * entrySign(which, ctx.kind)),
      postedOn: e.postedOn ?? '',
      target: e.categoryUid ? { kind: 'category', uid: e.categoryUid, label } : NO_TARGET,
      targetText: e.categoryUid ? label : '',
    }
  }
  return {
    statementOn: s.statementOn ?? '',
    opening: money(printed(s.openingBalanceCents, card)),
    closing: money(printed(s.closingBalanceCents, card)),
    minimum: s.minimumPaymentCents == null ? '' : money(s.minimumPaymentCents),
    dueOn: s.paymentDueOn ?? '',
    fee: entry('fee', detail.fee),
    interest: entry('interest', detail.interest),
  }
}

/** The request for the details typed; throws an {@link ApiError} naming the first field that is wrong. */
export function toInput(draft: DetailsDraft, ctx: DetailsContext): StatementInput {
  const card = isCard(ctx.kind)
  const amount = (text: string, field: string) => {
    const cents = parseAmount(text, ctx.digits, ctx.locale)
    if (cents === null) throw new ApiError('AMOUNT_INVALID', { field })
    return cents
  }
  if (!draft.statementOn) throw new ApiError('DATE_REQUIRED', { field: 'statementOn' })
  const opening = printed(amount(draft.opening, 'openingBalanceCents'), card)
  const closing = printed(amount(draft.closing, 'closingBalanceCents'), card)
  let minimum: number | null = null
  if (card && draft.minimum.trim()) {
    minimum = amount(draft.minimum, 'minimumPaymentCents')
    if (minimum < 0) throw new ApiError('AMOUNT_INVALID', { field: 'minimumPaymentCents' })
  }
  const entry = (which: 'fee' | 'interest', e: EntryDraft) => {
    if (!e.amount.trim()) return null
    const cents = amount(e.amount, which) * entrySign(which, ctx.kind)
    // No amount is no entry.
    if (cents === 0) return null
    if (e.targetText.trim() && e.target.kind !== 'category') {
      throw new ApiError('TARGET_UNKNOWN', { field: 'categoryUid' })
    }
    return {
      amountCents: cents,
      postedOn: e.postedOn || draft.statementOn,
      categoryUid: e.target.kind === 'category' ? e.target.uid : null,
    }
  }
  return {
    statementOn: draft.statementOn,
    openingBalanceCents: opening,
    closingBalanceCents: closing,
    currencyCode: ctx.currency,
    minimumPaymentCents: minimum,
    paymentDueOn: card && draft.dueOn ? draft.dueOn : null,
    fee: entry('fee', draft.fee),
    interest: entry('interest', draft.interest),
  }
}

/**
 * The statement's rows and figures after a tick request is answered: what the server said of the
 * transactions named, and nothing else changed.
 */
export function withTicks(detail: StatementDetail, ticks: StatementTicks): StatementDetail {
  const changed = new Map((ticks.transactions ?? []).map((t) => [t.uid, t]))
  return {
    ...detail,
    statement: ticks.statement,
    transactions: detail.transactions?.map((r) => {
      const t = changed.get(r.transaction?.uid)
      if (!t) return r
      return {
        ticked: t.ticked,
        transaction: { ...r.transaction!, clearedState: t.clearedState, version: t.version },
      }
    }),
  }
}
