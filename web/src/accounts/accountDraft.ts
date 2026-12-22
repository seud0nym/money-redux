import { ApiError } from '../api/errors'
import type { components } from '../api/schema'
import { formatAmountInput, parseAmount } from '../lib/amount'

export type AccountDetail = components['schemas']['AccountDetail']
export type AccountInput = components['schemas']['AccountInput']

export const KINDS = [
  'bank',
  'credit_card',
  'cash',
  'asset',
  'liability',
  'loan',
  'investment',
] as const

/** Credit-card fields: shown only for that kind. */
export const CARD_FIELDS = [
  'creditLimit',
  'minimumPayment',
  'paymentDueDay',
  'statementDay',
  'paymentRule',
] as const

/** What a bill that pays a card pays; '' is the amount on the bill. */
export const PAYMENT_RULES = ['', 'statement_balance'] as const

/** Which kind-dependent sections an account of `kind` shows. Mirrors the server's rules. */
export function sectionsFor(kind: string) {
  return {
    card: kind === 'credit_card',
    rate: kind !== 'loan' && kind !== 'investment',
    related: kind === 'investment',
    forecast: kind === 'bank' || kind === 'cash' || kind === 'credit_card',
  }
}

/** What the form holds: text for what is typed, so nothing is parsed until a save. */
export interface AccountDraft {
  name: string
  kind: string
  currencyCode: string
  groupUid: string
  openedOn: string
  closedOn: string
  relatedAccountUid: string
  favourite: boolean
  includeInForecast: boolean
  accountNumberLast4: string
  creditLimit: string
  minimumPayment: string
  paymentDueDay: string
  statementDay: string
  paymentRule: string
  annualRate: string
  notes: string
  // Not editable on this screen, but a replace sends them: they are kept as read.
  institutionUid: string | null
  loyaltyProgramUid: string | null
  sortOrder: number | null
  // An imported cash account's link to its investment account, which this screen does not show.
  keptRelatedAccountUid: string | null
}

/** Group choice on create: the server puts the account in its kind's default group. */
export const DEFAULT_GROUP = '__default'

export function newDraft(today: string, currencyCode: string): AccountDraft {
  return {
    name: '',
    kind: 'bank',
    currencyCode,
    groupUid: DEFAULT_GROUP,
    openedOn: today,
    closedOn: '',
    relatedAccountUid: '',
    favourite: false,
    includeInForecast: true,
    accountNumberLast4: '',
    creditLimit: '',
    minimumPayment: '',
    paymentDueDay: '',
    statementDay: '',
    paymentRule: '',
    annualRate: '',
    notes: '',
    institutionUid: null,
    loyaltyProgramUid: null,
    sortOrder: null,
    keptRelatedAccountUid: null,
  }
}

export function draftFromAccount(a: AccountDetail, digits: number, locale?: string): AccountDraft {
  const money = (cents?: number | null) =>
    cents == null ? '' : formatAmountInput(cents, digits, locale)
  return {
    name: a.name ?? '',
    kind: a.kind ?? '',
    currencyCode: a.currency ?? '',
    groupUid: a.groupUid ?? '',
    openedOn: a.openedOn ?? '',
    closedOn: a.closedOn ?? '',
    relatedAccountUid: a.relatedAccountUid ?? '',
    favourite: a.favourite ?? false,
    includeInForecast: a.includeInForecast ?? false,
    accountNumberLast4: a.accountNumberLast4 ?? '',
    creditLimit: money(a.creditLimitCents),
    minimumPayment: money(a.minimumPaymentCents),
    paymentDueDay: a.paymentDueDay == null ? '' : String(a.paymentDueDay),
    statementDay: a.statementDay == null ? '' : String(a.statementDay),
    paymentRule: a.paymentRule ?? '',
    annualRate: a.annualRateE6 == null ? '' : formatAmountInput(a.annualRateE6, 6, locale),
    notes: a.notes ?? '',
    institutionUid: a.institutionUid ?? null,
    loyaltyProgramUid: a.loyaltyProgramUid ?? null,
    sortOrder: a.sortOrder ?? null,
    keptRelatedAccountUid: a.relatedAccountUid ?? null,
  }
}

/**
 * The request that would save an account exactly as read, for a change to one field. Typed to need
 * every field of the request, so a new one cannot be left out and lost on save.
 */
export function inputFromAccount(a: AccountDetail): Required<AccountInput> {
  return {
    name: a.name ?? '',
    kind: a.kind ?? '',
    currencyCode: a.currency ?? '',
    groupUid: a.groupUid ?? null,
    institutionUid: a.institutionUid ?? null,
    openedOn: a.openedOn ?? '',
    closedOn: a.closedOn ?? null,
    relatedAccountUid: a.relatedAccountUid ?? null,
    favourite: a.favourite,
    includeInForecast: a.includeInForecast,
    sortOrder: a.sortOrder,
    accountNumberLast4: a.accountNumberLast4 ?? null,
    creditLimitCents: a.creditLimitCents ?? null,
    minimumPaymentCents: a.minimumPaymentCents ?? null,
    paymentDueDay: a.paymentDueDay ?? null,
    statementDay: a.statementDay ?? null,
    paymentRule: a.paymentRule ?? null,
    annualRateE6: a.annualRateE6 ?? null,
    loyaltyProgramUid: a.loyaltyProgramUid ?? null,
    notes: a.notes ?? null,
  }
}

const bad = (field: string) => new ApiError('BAD_REQUEST', { field })

/**
 * The request for a draft. Amounts are parsed to integer minor units at the currency's scale.
 * Throws an {@link ApiError} naming the field when something typed cannot be used; fields that do
 * not apply to the kind are left out, so the server's kind rules are not tripped by stale input.
 */
export function toInput(d: AccountDraft, digits: number, locale?: string): AccountInput {
  const s = sectionsFor(d.kind)
  if (!d.name.trim()) throw bad('name')
  if (!d.currencyCode) throw bad('currencyCode')
  if (!d.openedOn) throw bad('openedOn')
  const money = (text: string, field: string) => {
    if (!text.trim()) return null
    const v = parseAmount(text, digits, locale)
    if (v === null) throw new ApiError('AMOUNT_INVALID', { field })
    return v
  }
  const dayOfMonth = (field: 'paymentDueDay' | 'statementDay') => {
    const text = d[field].trim()
    if (!s.card || !text) return null
    const day = /^-?\d{1,2}$/.test(text) ? Number(text) : NaN
    if (!(day === -1 || (day >= 1 && day <= 31))) throw bad(field)
    return day
  }
  const dueDay = dayOfMonth('paymentDueDay')
  const statementDay = dayOfMonth('statementDay')
  const paymentRule = (s.card && d.paymentRule) || null
  if (paymentRule && statementDay === null) throw bad('statementDay')
  let rate: number | null = null
  if (s.rate && d.annualRate.trim()) {
    rate = parseAmount(d.annualRate, 6, locale)
    if (rate === null) throw new ApiError('AMOUNT_INVALID', { field: 'annualRateE6' })
  }
  return {
    name: d.name.trim(),
    kind: d.kind,
    currencyCode: d.currencyCode,
    // Left out, not null, so a create takes the kind's default group.
    ...(d.groupUid === DEFAULT_GROUP ? {} : { groupUid: d.groupUid || null }),
    institutionUid: d.institutionUid,
    openedOn: d.openedOn,
    closedOn: d.closedOn || null,
    relatedAccountUid: s.related ? d.relatedAccountUid || null : d.keptRelatedAccountUid,
    favourite: d.favourite,
    includeInForecast: d.includeInForecast,
    sortOrder: d.sortOrder,
    accountNumberLast4: d.accountNumberLast4.trim() || null,
    creditLimitCents: s.card ? money(d.creditLimit, 'creditLimitCents') : null,
    minimumPaymentCents: s.card ? money(d.minimumPayment, 'minimumPaymentCents') : null,
    paymentDueDay: dueDay,
    statementDay,
    paymentRule,
    annualRateE6: rate,
    loyaltyProgramUid: d.loyaltyProgramUid,
    notes: d.notes.trim() || null,
  }
}
