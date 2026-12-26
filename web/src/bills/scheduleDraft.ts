import { ApiError } from '../api/errors'
import { emptyLine, isBlankLine, NO_TARGET } from '../register/draft'
import type { EntryContext, LineDraft, Target } from '../register/draft'
import { formatAmountInput, parseAmount } from '../lib/amount'
import { newUid } from '../lib/uid'
import type { ScheduleDetail, ScheduleInput } from './useSchedule'

export type BillType = 'bill' | 'deposit' | 'transfer'
export const BILL_TYPES: readonly BillType[] = ['bill', 'deposit', 'transfer']
export const FREQUENCIES = ['once', 'daily', 'weekly', 'semi_monthly', 'monthly', 'yearly'] as const
export type Frequency = (typeof FREQUENCIES)[number]
/** Methods the user may choose; the worked-out ones are only kept as imported. */
export const CHOSEN_METHODS = ['fixed', 'average'] as const

/** The last day of the month. */
export const LAST_DAY = -1

/**
 * A schedule as typed. Amounts are text, as entered: positive is the direction of the type (money
 * out for a bill or transfer, in for a deposit), so the sign is applied on save.
 */
export interface ScheduleDraft {
  uid?: string
  /**
   * For a new schedule: the uid it is created with, made once per entry, so that saving again after
   * a lost answer finds the one already made instead of making a second.
   */
  newUid?: string
  version?: number
  type: BillType
  accountUid: string
  /**
   * The account's currency when it was chosen: the one the amounts are typed in. A save names it,
   * and the server refuses it if the account's currency has changed since. For a stored reminder
   * with no account it is the book's base currency, and no save names it. Empty on a new schedule
   * until an account is chosen. Kept while none is, so that choosing one cannot relabel the amounts.
   */
  currency: string
  payeeUid?: string
  payeeName?: string
  payeeText: string
  number: string
  memo: string
  amount: string
  lines: LineDraft[]
  amountMethod: string
  estimateCount: string
  frequency: Frequency
  intervalCount: string
  /** Empty: the start's day. */
  monthDay: string
  monthDay2: string
  startOn: string
  /** Empty on a new schedule. */
  nextDueOn: string
  endOn: string
  maxOccurrences: string
  autoEnter: boolean
  /** How many days before the due date; used only with `autoEnter`. */
  autoEnterDays: string
}

export function newSchedule(startOn: string): ScheduleDraft {
  return {
    newUid: newUid(),
    type: 'bill',
    accountUid: '',
    currency: '',
    payeeText: '',
    number: '',
    memo: '',
    amount: '',
    lines: [emptyLine()],
    amountMethod: 'fixed',
    estimateCount: '3',
    frequency: 'monthly',
    intervalCount: '1',
    monthDay: '',
    monthDay2: '',
    startOn,
    nextDueOn: '',
    endOn: '',
    maxOccurrences: '',
    autoEnter: false,
    autoEnterDays: '0',
  }
}

const signOf = (type: BillType) => (type === 'deposit' ? 1 : -1)
/** `cents` with the sign of the type, never -0. */
const signed = (cents: number, type: BillType) => (cents === 0 ? 0 : cents * signOf(type))

function typeOf(s: ScheduleDetail): BillType {
  const lines = s.lines ?? []
  if (lines.length === 1 && lines[0].transferAccountUid && s.amountCents <= 0) return 'transfer'
  return s.amountCents > 0 ? 'deposit' : 'bill'
}

export function draftFromSchedule(s: ScheduleDetail, ctx: EntryContext): ScheduleDraft {
  const type = typeOf(s)
  // The currency read with the amounts: the account list may be an older read.
  const currency = s.currency ?? ctx.currency
  const digits = ctx.minorUnits(currency)
  const text = (cents: number) => formatAmountInput(signed(cents, type), digits, ctx.locale)
  const lines = (s.lines ?? []).map((l, i): LineDraft => {
    let target: Target = NO_TARGET
    if (l.transferAccountUid) {
      target = {
        kind: 'transfer',
        accountUid: l.transferAccountUid,
        label: ctx.transferLabel(l.transferAccountUid),
      }
    } else if (l.categoryUid) {
      target = {
        kind: 'category',
        uid: l.categoryUid,
        label: (l.categoryPath ?? []).join(ctx.pathSeparator),
      }
    }
    return {
      key: `schedule-line-${i}`,
      uid: l.uid,
      target,
      targetText: target.kind === 'none' ? '' : target.label,
      memo: l.memo ?? '',
      amount: text(l.amountCents),
      otherAmount: '',
    }
  })
  return {
    uid: s.uid,
    version: s.version,
    type,
    accountUid: s.accountUid ?? '',
    currency,
    payeeUid: s.payeeUid ?? undefined,
    payeeName: s.payeeUid ? (s.payeeName ?? '') : undefined,
    payeeText: s.payeeUid ? (s.payeeName ?? '') : '',
    number: s.number ?? '',
    memo: s.memo ?? '',
    amount: text(s.amountCents),
    lines: lines.length > 0 ? lines : [emptyLine()],
    amountMethod: s.amountMethod ?? 'fixed',
    estimateCount: s.estimateCount != null ? String(s.estimateCount) : '3',
    frequency: s.frequency as Frequency,
    intervalCount: String(s.intervalCount),
    monthDay: s.monthDay != null ? String(s.monthDay) : '',
    monthDay2: s.monthDay2 != null ? String(s.monthDay2) : '',
    startOn: s.startOn ?? '',
    nextDueOn: s.nextDueOn ?? '',
    endOn: s.endOn ?? '',
    maxOccurrences: s.maxOccurrences != null ? String(s.maxOccurrences) : '',
    autoEnter: s.autoEnter,
    autoEnterDays: String(s.autoEnterDays),
  }
}

export const usesMonthDay = (f: Frequency) =>
  f === 'monthly' || f === 'semi_monthly' || f === 'yearly'

/** A whole number of at least 1 as typed, or null. */
export function wholeNumber(text: string): number | null {
  const s = text.trim()
  if (!/^\d{1,9}$/.test(s)) return null
  const n = Number(s)
  return n >= 1 ? n : null
}

/** The most days early the server enters a bill, as Money. */
const MAX_DAYS_EARLY = 31

/** Days early as typed, none when left empty. Throws as the server would when out of range. */
function daysEarly(text: string): number {
  const s = text.trim()
  const n = Number(s)
  if (!/^\d{0,9}$/.test(s) || n > MAX_DAYS_EARLY) {
    throw new ApiError('BAD_REQUEST', { field: 'autoEnterDays' })
  }
  return n
}

/** The rule's days of the month as numbers; undefined where the start's day applies. */
export function ruleDays(d: Pick<ScheduleDraft, 'frequency' | 'monthDay' | 'monthDay2'>) {
  return {
    monthDay: usesMonthDay(d.frequency) && d.monthDay ? Number(d.monthDay) : undefined,
    monthDay2: d.frequency === 'semi_monthly' && d.monthDay2 ? Number(d.monthDay2) : undefined,
  }
}

/** Whether the typed rule differs from the stored one, so the stored next date no longer holds. */
export function ruleChanged(d: ScheduleDraft, s: ScheduleDraft): boolean {
  return (
    d.frequency !== s.frequency ||
    (d.frequency !== 'once' && d.intervalCount !== s.intervalCount) ||
    d.monthDay !== s.monthDay ||
    d.monthDay2 !== s.monthDay2 ||
    d.startOn !== s.startOn
  )
}

/**
 * The request a draft makes, checked first so that typing errors are reported by field. `stored` is
 * the draft as read, for an existing schedule. Throws an {@link ApiError} as the server would.
 */
export function toInput(
  d: ScheduleDraft,
  ctx: EntryContext,
  stored?: ScheduleDraft,
): ScheduleInput {
  const payeeText = d.payeeText.trim()
  const picked = d.payeeUid && payeeText === (d.payeeName ?? '').trim()
  const digits = ctx.minorUnits(ctx.currency)
  const cents = (text: string, field: string) => {
    const n = parseAmount(text, digits, ctx.locale)
    if (n === null) throw new ApiError('AMOUNT_INVALID', { field })
    return signed(n, d.type)
  }
  const count = (text: string, field: string) => {
    const n = wholeNumber(text)
    if (n === null) throw new ApiError('BAD_REQUEST', { field })
    return n
  }

  // Only a reminder stored with no account may be saved without one.
  if (!d.accountUid && !(stored && !stored.accountUid)) {
    throw new ApiError('BAD_REQUEST', { field: 'accountUid' })
  }
  if (!d.startOn) throw new ApiError('DATE_REQUIRED', { field: 'startOn' })
  const total = cents(d.amount, 'amountCents')
  const split = d.type !== 'transfer' && d.lines.length > 1
  const kept = split ? d.lines.filter((l) => !isBlankLine(l)) : d.lines.slice(0, 1)
  const lines = kept.map((l, i): ScheduleInput['lines'][number] => {
    if (d.type === 'transfer' && l.target.kind !== 'transfer') {
      throw new ApiError('BAD_REQUEST', { field: 'transferAccountUid' })
    }
    if (l.target.kind === 'none' && l.targetText.trim()) {
      throw new ApiError('TARGET_UNKNOWN', { field: split ? `splits[${i}]` : 'categoryUid' })
    }
    return {
      uid: d.uid ? (l.uid ?? null) : null,
      amountCents: split ? cents(l.amount, `splits[${i}].amountCents`) : total,
      categoryUid: l.target.kind === 'category' ? l.target.uid : null,
      transferAccountUid: l.target.kind === 'transfer' ? l.target.accountUid : null,
      memo: l.memo.trim() || null,
    }
  })
  if (
    lines.length === 0 ||
    lines.reduce((sum, l) => sum + BigInt(l.amountCents), 0n) !== BigInt(total)
  ) {
    throw new ApiError('SPLITS_DO_NOT_SUM')
  }

  const days = ruleDays(d)
  // Null keeps the stored next date, or lets a changed rule work out its own.
  const nextDueOn = d.uid && stored && d.nextDueOn !== stored.nextDueOn ? d.nextDueOn || null : null
  return {
    uid: d.uid ? null : (d.newUid ?? null),
    accountUid: d.accountUid || null,
    payeeUid: picked ? (d.payeeUid as string) : null,
    newPayeeName: !picked && payeeText ? payeeText : null,
    memo: d.memo.trim() || null,
    number: d.number.trim() || null,
    amountCents: total,
    currencyCode: d.accountUid ? d.currency : null,
    amountMethod: d.amountMethod,
    estimateCount: d.amountMethod === 'average' ? count(d.estimateCount, 'estimateCount') : null,
    frequency: d.frequency,
    intervalCount: d.frequency === 'once' ? 1 : count(d.intervalCount, 'intervalCount'),
    monthDay: days.monthDay ?? null,
    monthDay2: days.monthDay2 ?? null,
    startOn: d.startOn,
    nextDueOn,
    endOn: d.endOn || null,
    maxOccurrences: d.maxOccurrences.trim() ? count(d.maxOccurrences, 'maxOccurrences') : null,
    autoEnter: d.autoEnter,
    autoEnterDays: d.autoEnter ? daysEarly(d.autoEnterDays) : 0,
    lines,
  }
}
