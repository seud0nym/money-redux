import { ApiError } from '../api/errors'
import type { components } from '../api/schema'
import { formatFigureInput, MAX_SCALED, parseAmount, parseScaled } from '../lib/amount'
import type { MinorUnits } from '../lib/currency'
import { isExact } from '../lib/scaled'
import { newUid } from '../lib/uid'
import { activityOf } from './activities'
import type { Figure } from './activities'
import type { InvestmentTxn } from './useInvestmentTxns'

export type InvestmentTxnDetail = components['schemas']['InvestmentTxnDetail']
export type InvestmentTxnInput = components['schemas']['InvestmentTxnInput']

const QUANTITY_SCALE = 8
const PRICE_SCALE = 10

/** The security chosen, and the currency its price is typed in. */
export interface PickedSecurity {
  uid: string
  name: string
  currency: string
}

/** The figures of a transaction as text; those its activity does not have are kept, but not saved. */
type Figures = Record<Figure, string>

/** An investment transaction as typed in its form. */
export interface InvestmentDraft extends Figures {
  /** The transaction as read, when it is edited or shown; absent for a new one. */
  stored?: Stored
  /** For a new transaction: the uid it is created with, once per entry, so that a retry is safe. */
  newUid?: string
  postedOn: string
  activity: string
  /** The one picked: chosen only while the text still reads its name. */
  security?: PickedSecurity
  securityText: string
  /** The account its cash comes from or goes to; empty when none is chosen. */
  cashUid: string
  memo: string
  /** The account's currency when the figures were typed, which the server checks. */
  currency: string
  /**
   * Of quantity, price and total, the one that is worked out from the others, and again when one of
   * them changes. None until two are typed.
   */
  workedOut?: Worked
}

export type Worked = Exclude<Figure, 'commission'>

/** What a save needs of the transaction it replaces. */
interface Stored extends Pick<
  InvestmentTxnDetail,
  | 'activity'
  | 'quantityE8'
  | 'priceE10'
  | 'commissionCents'
  | 'totalCents'
  | 'clearedState'
  | 'voided'
> {
  uid: string
  version: number
  /** Where its cash is, if it is in the book. */
  cashUid?: string
  /** Counted in the total, and from Money only. */
  accruedInterestCents: number
  /** Its figures as text, to tell whether they were changed. */
  text: Figures
}

/** What turning figures into text, and back, needs to know. */
export interface FigureContext {
  minorUnits: MinorUnits
  locale?: string
}

export function emptyInvestmentDraft(
  postedOn: string,
  currency: string,
  cashUid: string,
): InvestmentDraft {
  return {
    newUid: newUid(),
    postedOn,
    activity: 'buy',
    securityText: '',
    cashUid,
    memo: '',
    currency,
    quantity: '',
    price: '',
    commission: '',
    total: '',
  }
}

type Read = Pick<InvestmentTxnDetail, 'quantityE8' | 'priceE10' | 'commissionCents' | 'totalCents'>

/** Figures as text to edit: exactly what they are, without the zeros at the end. */
function figuresText(r: Read, currency: string, ctx: FigureContext): Figures {
  const text = (value: number | string | null | undefined, scale: number, least: number) =>
    value == null ? '' : formatFigureInput(value, scale, least, ctx.locale)
  const digits = ctx.minorUnits(currency)
  return {
    quantity: text(r.quantityE8, QUANTITY_SCALE, 0),
    price: text(r.priceE10, PRICE_SCALE, 2),
    commission: text(r.commissionCents, digits, digits),
    total: text(r.totalCents, digits, digits),
  }
}

/**
 * A transaction read for editing, as a draft.
 *
 * @param cashUid the account the cash starts in, if the activity becomes one that has cash
 */
export function draftFromDetail(
  d: InvestmentTxnDetail,
  cashUid: string,
  ctx: FigureContext,
): InvestmentDraft {
  const { activity = '', currencyCode: currency = '', cash } = d
  const text = figuresText(d, currency, ctx)
  return {
    stored: {
      uid: d.uid ?? '',
      version: d.version,
      activity,
      quantityE8: d.quantityE8,
      priceE10: d.priceE10,
      commissionCents: d.commissionCents,
      totalCents: d.totalCents,
      clearedState: d.clearedState,
      voided: d.voided,
      cashUid: cash?.accountUid,
      accruedInterestCents: Math.abs(d.accruedInterestCents ?? 0),
      text,
    },
    postedOn: d.postedOn ?? '',
    activity,
    security: d.securityUid
      ? { uid: d.securityUid, name: d.securityName ?? '', currency: d.priceCurrencyCode ?? '' }
      : undefined,
    securityText: d.securityName ?? '',
    // One whose cash is not in the book stays so until an account is chosen.
    cashUid: cash?.accountUid ?? (activityOf(activity).cash ? '' : cashUid),
    memo: d.memo ?? '',
    currency,
    ...text,
  }
}

/** A row of the list as a draft, only to be shown: its figures are in today's units. */
export function draftFromInvestmentRow(
  r: InvestmentTxn,
  currency: string,
  ctx: FigureContext,
): InvestmentDraft {
  return draftFromDetail(
    {
      ...r,
      priceCurrencyCode: r.securityCurrency,
      currencyCode: currency,
      imported: false,
    },
    '',
    ctx,
  )
}

/** The security chosen, while the text reads its name. */
export function chosenSecurity(d: InvestmentDraft): PickedSecurity | undefined {
  return d.security && d.securityText.trim() === d.security.name.trim() ? d.security : undefined
}

/** Whether a price is in another currency than the total, so that neither gives the other. */
export function inOtherCurrency(d: InvestmentDraft): boolean {
  const security = chosenSecurity(d)
  return security !== undefined && security.currency !== d.currency
}

/** Whether a draft differs from the one it started as, by more than what follows from it. */
export function isInvestmentChanged(d: InvestmentDraft, start: InvestmentDraft): boolean {
  const ignored = new Set(['stored', 'currency', 'workedOut'])
  const typed = (x: InvestmentDraft) =>
    JSON.stringify(x, (k, v: unknown) => (ignored.has(k) ? undefined : v))
  return d !== start && typed(d) !== typed(start)
}

/** The draft in the account's currency as it is now, unless an amount is typed in the one it had. */
export function followAccount(d: InvestmentDraft, currency: string): InvestmentDraft {
  return d.currency === currency || d.commission.trim() || d.total.trim() ? d : { ...d, currency }
}

// ---- working out ------------------------------------------------------------------------------

/** Rounded half-up; both are positive, or `n` is 0. */
function divide(n: bigint, by: bigint): bigint {
  return (2n * n + by) / (2n * by)
}

const E18 = 10n ** BigInt(QUANTITY_SCALE + PRICE_SCALE)

/**
 * A figure from the others, by the server's rule for them: the total is quantity x price, plus the
 * commission and any accrued interest, or less the commission for a sale. Undefined when the others
 * do not give one.
 */
function workOut(d: InvestmentDraft, which: Worked, ctx: FigureContext): string | undefined {
  const digits = ctx.minorUnits(d.currency)
  const has = activityOf(d.activity).figures
  const read = (figure: Figure, scale: number) => {
    const value = parseScaled(d[figure], scale, ctx.locale)
    return value === null || value < 0n || value > largest(figure) ? undefined : value
  }
  const paid = has.includes('commission') && d.commission.trim() ? read('commission', digits) : 0n
  if (paid === undefined) return undefined
  const sale = d.activity === 'sell'
  const interest = sale || d.activity === 'buy' ? (d.stored?.accruedInterestCents ?? 0) : 0
  if (!isExact(interest)) return undefined
  const accrued = BigInt(interest)
  const extra = (sale ? -paid : paid) + accrued

  const quantity = which === 'quantity' ? undefined : read('quantity', QUANTITY_SCALE)
  const price = which === 'price' ? undefined : read('price', PRICE_SCALE)
  const unit = 10n ** BigInt(digits)
  if (which === 'total') {
    if (quantity === undefined || price === undefined) return undefined
    return figure('total', divide(quantity * price * unit, E18) + extra, digits, digits, ctx)
  }
  const total = read('total', digits)
  const by = quantity ?? price
  if (total === undefined || !by) return undefined
  const gross = total - extra
  if (gross < 0n) return undefined
  if (gross === 0n) {
    if (which === 'quantity') return undefined
    // Units added at no cost have no price, rather than one of 0.
    if (!has.includes('commission')) return ''
  }
  const [scale, least] = which === 'price' ? [PRICE_SCALE, 2] : [QUANTITY_SCALE, 0]
  return figure(which, divide(gross * E18, by * unit), scale, least, ctx)
}

/** The largest figure the server takes: a quantity or price is sent as a string, an amount as a number. */
function largest(which: Figure): bigint {
  return which === 'quantity' || which === 'price' ? MAX_SCALED : BigInt(Number.MAX_SAFE_INTEGER)
}

/** A figure worked out as text, if it is one that could have been typed. */
function figure(which: Worked, value: bigint, scale: number, least: number, ctx: FigureContext) {
  if (value < 0n || value > largest(which)) return undefined
  return formatFigureInput(value, scale, least, ctx.locale)
}

const WORKED: readonly Worked[] = ['quantity', 'price', 'total']

/**
 * The draft once a field has been left with a change: of quantity, price and total, the one left
 * empty is worked out from the other two and the commission. With all three there, the one worked
 * out before is again; correcting that one itself changes the price instead, or for a price the
 * total, as the three must agree.
 *
 * @param changed what was changed; a change of activity counts as one of the commission, which it
 *     can add or take away
 */
export function settle(
  d: InvestmentDraft,
  changed: Figure | 'security',
  ctx: FigureContext,
): InvestmentDraft {
  const has = activityOf(d.activity).figures
  if (!has.includes('price') || inOtherCurrency(d)) return { ...d, workedOut: undefined }
  const empty = WORKED.filter((f) => !d[f].trim())
  if (empty.length > 1) return { ...d, workedOut: undefined }
  let which: Worked | undefined = empty[0] ?? d.workedOut
  if (empty.length === 0 && (!which || which === changed)) {
    if (changed === 'security') return d
    which = changed === 'total' ? 'price' : 'total'
  }
  if (!which) return d
  const value = workOut(d, which, ctx)
  // With a figure that cannot be read, all stay as they are until it is put right.
  if (value === undefined) return { ...d, workedOut: empty.length ? undefined : which }
  return { ...d, [which]: value, workedOut: value ? which : undefined }
}

// ---- saving -----------------------------------------------------------------------------------

/** What a save sends: a new transaction, or the one it replaces at the version read. */
export interface InvestmentSave {
  uid?: string
  version?: number
  /** The question about reconciled transactions the user said yes to, when the server asked. */
  confirmReconciled?: number
  input: InvestmentTxnInput
}

const FIELDS = {
  quantity: 'quantityE8',
  price: 'priceE10',
  commission: 'commissionCents',
  total: 'totalCents',
} as const satisfies Record<Figure, string>

/**
 * The request a draft makes, checked first so that typing errors are reported by field before
 * anything is sent. Throws an {@link ApiError} with a code and field, as the server would.
 */
export function toInvestmentSave(d: InvestmentDraft, ctx: FigureContext): InvestmentSave {
  const { stored } = d
  const activity = activityOf(d.activity)
  if (!d.postedOn) throw new ApiError('DATE_REQUIRED', { field: 'postedOn' })
  const security = chosenSecurity(d)
  if (!security && (activity.needsSecurity || d.securityText.trim())) {
    throw new ApiError('SECURITY_REQUIRED', { field: 'securityUid' })
  }
  const cashUid = activity.cash ? d.cashUid : ''
  if (activity.cash && !cashUid && !(stored && activityOf(stored.activity ?? '').cash)) {
    throw new ApiError('TRANSFER_ACCOUNT_REQUIRED', { field: 'cashAccountUid' })
  }
  const figures = figuresOf(d, ctx)
  return {
    uid: stored?.uid,
    version: stored?.version,
    input: {
      uid: stored ? null : (d.newUid ?? null),
      postedOn: d.postedOn,
      activity: d.activity,
      securityUid: security?.uid ?? null,
      ...figures,
      priceCurrencyCode: figures.priceE10 == null ? null : (security?.currency ?? null),
      currencyCode: d.currency,
      // Left out, it stays where it is.
      cashAccountUid: cashUid && cashUid !== stored?.cashUid ? cashUid : null,
      memo: d.memo.trim() || null,
      clearedState: stored?.clearedState ?? 'uncleared',
      voided: stored?.voided ?? false,
    },
  }
}

/** The figures to send: those read, if none was changed, as Money's need not agree to the cent. */
function figuresOf(d: InvestmentDraft, ctx: FigureContext): Read {
  const { stored } = d
  const all = Object.keys(FIELDS) as Figure[]
  if (stored && d.activity === stored.activity && all.every((f) => d[f] === stored.text[f])) {
    const { quantityE8, priceE10, commissionCents, totalCents } = stored
    // One too large to have been read exactly would be changed, as in `markedInput`.
    const inexact = all.find((f) => !isExact(stored[FIELDS[f]] ?? 0))
    if (inexact) throw new ApiError('AMOUNT_INVALID', { field: FIELDS[inexact] })
    return { quantityE8, priceE10, commissionCents, totalCents }
  }
  const digits = ctx.minorUnits(d.currency)
  return {
    quantityE8: typed(d, 'quantity', QUANTITY_SCALE, ctx, parseScaled)?.toString() ?? null,
    priceE10: typed(d, 'price', PRICE_SCALE, ctx, parseScaled)?.toString() ?? null,
    commissionCents: typed(d, 'commission', digits, ctx, parseAmount),
    totalCents: typed(d, 'total', digits, ctx, parseAmount),
  }
}

/** A figure as typed; null where the activity has none, or can do without it. */
function typed<T extends bigint | number>(
  d: InvestmentDraft,
  which: Figure,
  scale: number,
  ctx: FigureContext,
  parse: (text: string, digits: number, locale?: string) => T | null,
): T | null {
  const has = activityOf(d.activity).figures
  if (!has.includes(which)) return null
  const field = FIELDS[which]
  if (!d[which].trim()) {
    const costed = !has.includes('commission') && has.includes('price')
    if (which === 'commission' || (costed && which === 'price')) return null
    throw new ApiError(costed && which === 'total' ? 'COST_REQUIRED' : 'FIGURE_REQUIRED', { field })
  }
  const value = parse(d[which], scale, ctx.locale)
  if (value === null || (which === 'quantity' && !value)) {
    throw new ApiError('AMOUNT_INVALID', { field })
  }
  if (value < 0) throw new ApiError('FIGURE_NEGATIVE', { field })
  return value
}
