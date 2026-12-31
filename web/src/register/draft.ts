import { ApiError } from '../api/errors'
import { formatAmountInput, parseAmount } from '../lib/amount'
import type { MinorUnits } from '../lib/currency'
import { newUid } from '../lib/uid'
import { classifiedFrom, hasValues, overlaid, toAssigned, withValue } from './classified'
import type { Classified, ClassValue } from './classified'
import { directionOf, typeNames } from './entryTypes'
import type { EntryType } from './entryTypes'
import type { CategoryKind, PayeeLast, Save, TxnDetail, TxnInput } from './useEntry'
import type { RegisterRow } from './useRegister'

/** What a line posts to: nothing yet (uncategorised), a category, or another account (a transfer). */
export type Target =
  | { kind: 'none' }
  | { kind: 'category'; uid: string; label: string }
  | { kind: 'transfer'; accountUid: string; label: string }

export const NO_TARGET: Target = { kind: 'none' }

/** One split line as typed. Amounts are text until saved; `targetText` is the picker's text. */
export interface LineDraft {
  /** Stable React key. */
  key: string
  /** The existing line kept on save, so its classifications and transfer stay. */
  uid?: string
  target: Target
  targetText: string
  memo: string
  amount: string
  /** For a transfer to an account in another currency: the amount on its side, without a sign. */
  otherAmount: string
  /** The other account's currency when it was picked or read: the one `otherAmount` is typed in. */
  otherCurrency?: string
  /** The line's own classification values, each in place of the transaction's. */
  classified?: Classified
}

/**
 * A transaction as typed in the entry row. One line is the simple form; more is a split. Its
 * amounts, the lines' too, are in the direction of its type: a line of the opposite direction is
 * negative. With no type (a loan's) they are as the account counts them.
 */
export interface Draft {
  /** None in a loan, whose form has no types. */
  type?: EntryType
  /** Whether the user has chosen the type, which a payee's fill then keeps. */
  typePicked?: boolean
  /** The transaction edited; absent for a new one. */
  uid?: string
  /**
   * For a new transaction: the uid it is created with, made once per entry. Every save of the entry
   * sends it, so a save sent again after a lost answer finds the one already made instead of making
   * a second (the server answers with that transaction, or `UID_IN_USE` if the entry has changed since).
   */
  newUid?: string
  /** The version of the transaction read for editing, sent back so a stale save is refused. */
  version?: number
  postedOn: string
  number: string
  payeeUid?: string
  /** The payee picked: its uid is used only while the text still reads its name. */
  payeeName?: string
  payeeText: string
  memo: string
  /**
   * The account's currency when the entry was started: the one its amounts are typed in. A save
   * names it, and the server refuses it if the account's currency has changed since.
   */
  currency: string
  amount: string
  clearedState: TxnInput['clearedState']
  voided: boolean
  /** The lines, but for a transfer. */
  lines: LineDraft[]
  /**
   * A transfer's one line. Its target is the other account, kept while another is typed: it is the
   * one chosen only while `targetText` reads its name. Kept beside `lines`, so that changing the
   * type and back loses neither.
   */
  transfer: LineDraft
  /** Whether the transfer is into this account (this one is To) rather than out of it. */
  incoming: boolean
  /** What is typed where a transfer has this account, while that is not its name. */
  ownText?: string
  /** The transaction's classification values. */
  classified?: Classified
}

/** What turning text into a request, or a transaction into text, needs to know. */
export interface EntryContext {
  accountUid: string
  currency: string
  locale?: string
  /** The book's minor units per currency: the scale of every amount typed or shown. */
  minorUnits: MinorUnits
  /** The currency of another account, for a transfer line. */
  currencyOf: (accountUid: string) => string | undefined
  /** Whether a line can transfer to an account from one in `currency`; to any account by default. */
  canTransfer?: (accountUid: string, currency: string) => boolean
  /** A transfer target's label. */
  transferLabel: (accountUid: string) => string
  /** Joins a category's path into its label. */
  pathSeparator: string
}

/** What a register's entry form also needs to know. */
export interface RegisterContext extends EntryContext {
  /** The account's kind, which gives its transactions' types. */
  kind: string
  accountName: (accountUid: string) => string
}

let keys = 0
function nextKey(): string {
  keys += 1
  return `line-${keys}`
}

export function emptyLine(): LineDraft {
  return {
    key: nextKey(),
    target: NO_TARGET,
    targetText: '',
    memo: '',
    amount: '',
    otherAmount: '',
  }
}

export function emptyDraft(postedOn: string, currency: string, type?: EntryType): Draft {
  return {
    type,
    newUid: newUid(),
    postedOn,
    number: '',
    payeeText: '',
    memo: '',
    currency,
    amount: '',
    clearedState: 'uncleared',
    voided: false,
    lines: [emptyLine()],
    transfer: emptyLine(),
    incoming: false,
  }
}

/** Which kind of category a typed amount suggests: `positive` for one above zero. */
export interface KindBySign {
  positive: CategoryKind
  /** For no amount, zero, or one that cannot be read. */
  blank: CategoryKind
}

/** In a register a positive amount is money in. */
export const REGISTER_KINDS: KindBySign = { positive: 'income', blank: 'expense' }

/** The kinds that amounts in the direction of a type suggest. */
export function kindsOf(type: EntryType | undefined): KindBySign {
  if (!type) return REGISTER_KINDS
  const kind = type === 'in' ? 'income' : 'expense'
  return { positive: kind, blank: kind }
}

export function kindOfAmount(text: string, ctx: EntryContext, kinds: KindBySign): CategoryKind {
  // A bill has no currency until there is an account.
  const cents = ctx.currency ? parseAmount(text, ctx.minorUnits(ctx.currency), ctx.locale) : null
  if (!cents) return kinds.blank
  if (cents > 0) return kinds.positive
  return kinds.positive === 'income' ? 'expense' : 'income'
}

/** A line with nothing typed in it, which a split drops. */
export function isBlankLine(l: LineDraft): boolean {
  return (
    l.target.kind === 'none' &&
    !l.targetText.trim() &&
    !l.memo.trim() &&
    !l.amount.trim() &&
    !hasValues(l.classified)
  )
}

/** The amounts typed, and the currency they are typed in. */
export type Amounts = Pick<Draft, 'amount' | 'currency' | 'lines'>

/**
 * The amounts with the accounts' currencies as they are now, wherever none is typed in the currency
 * held. An amount already typed keeps the currency it was typed in. Clearing the total is how the
 * user starts over in a new currency, so its lines' amounts, typed in the old one, go with it, and
 * so do the transfers no longer possible. The same object when nothing changes.
 */
export function followCurrency<T extends Amounts>(d: T, ctx: EntryContext): T {
  const restart = d.currency !== ctx.currency && !d.amount.trim()
  let changed = restart
  const lines = d.lines.map((line): LineDraft => {
    const l = restart ? { ...dropTransfer(line, ctx), amount: '' } : line
    if (l.target.kind !== 'transfer' || l.otherAmount.trim()) return l
    const now = ctx.currencyOf(l.target.accountUid)
    if (now === l.otherCurrency) return l
    changed = true
    return { ...l, otherCurrency: now }
  })
  return changed ? { ...d, currency: restart ? ctx.currency : d.currency, lines } : d
}

/** As {@link followCurrency}, for a whole draft with the line it has as a transfer. */
export function followEntry(d: Draft, ctx: EntryContext): Draft {
  const followed = followCurrency(d, ctx)
  const [transfer] = followCurrency({ ...d, lines: [d.transfer] }, ctx).lines
  return transfer === d.transfer ? followed : { ...followed, transfer }
}

/** The lines a draft saves: a transfer's one, or the others. */
export function entryLines(d: Draft): LineDraft[] {
  return d.type === 'transfer' ? [d.transfer] : d.lines
}

/**
 * The values the form shows for the transaction. With one line, that line's own values are what
 * counts for it, so they show here; a split shows only the transaction's.
 */
export function shownValues(d: Draft): Classified | undefined {
  const lines = entryLines(d)
  return lines.length === 1 ? overlaid(d.classified, lines[0].classified) : d.classified
}

/**
 * The draft with a classification's value set, or removed, for the transaction. With one line, its
 * own value of that classification is dropped, so that the one set counts.
 */
export function setValue(d: Draft, classificationUid: string, value?: ClassValue): Draft {
  const without = (l: LineDraft): LineDraft =>
    l.classified?.[classificationUid]
      ? { ...l, classified: withValue(l.classified, classificationUid, undefined) }
      : l
  return {
    ...d,
    classified: withValue(d.classified, classificationUid, value),
    transfer: without(d.transfer),
    lines: d.lines.length === 1 ? [without(d.lines[0])] : d.lines,
  }
}

/** An amount in the direction of the draft's type as the account counts it. */
function signed(cents: number, d: Pick<Draft, 'type' | 'incoming'>): number {
  const out = d.type === 'out' || (d.type === 'transfer' && !d.incoming)
  return out && cents !== 0 ? -cents : cents
}

/** One end of a transfer. */
export type Side = 'from' | 'to'

/** Whether this account, rather than the other one, is at an end of the transfer. */
function isOwn(d: Draft, side: Side): boolean {
  return d.incoming === (side === 'to')
}

/** What a transfer's From or To reads. */
export function accountText(d: Draft, side: Side, ctx: RegisterContext): string {
  return isOwn(d, side) ? (d.ownText ?? ctx.accountName(ctx.accountUid)) : d.transfer.targetText
}

/** The draft with text typed in From or To. */
export function typeAccount(d: Draft, side: Side, text: string, ctx: RegisterContext): Draft {
  if (!isOwn(d, side)) return { ...d, transfer: { ...d.transfer, targetText: text } }
  return { ...d, ownText: text === ctx.accountName(ctx.accountUid) ? undefined : text }
}

/**
 * The draft with an account chosen in From or To. One end is always this account: choosing another
 * account where it was puts it at the other end, and choosing it there does the same.
 */
export function pickAccount(d: Draft, side: Side, uid: string, ctx: RegisterContext): Draft {
  const own = uid === ctx.accountUid
  const { target } = d.transfer
  return {
    ...d,
    ownText: undefined,
    incoming: own ? side === 'to' : side === 'from',
    transfer: own
      ? { ...d.transfer, targetText: target.kind === 'none' ? '' : target.label }
      : pickTarget(
          d.transfer,
          { kind: 'transfer', accountUid: uid, label: ctx.accountName(uid) },
          ctx,
        ),
  }
}

/** Whether a draft differs from the one it started as, by more than a new one's type. */
export function isChanged(d: Draft, start: Draft): boolean {
  const ignored = new Set(['key', 'typePicked', 'currency', 'otherCurrency'])
  if (!d.uid) ignored.add('type')
  // A new entry's values typed and cleared again are none.
  const typed = (x: Draft) =>
    JSON.stringify(x, (k, v: unknown) =>
      ignored.has(k) || (!d.uid && k === 'classified' && !hasValues(v as Classified))
        ? undefined
        : v,
    )
  return d !== start && typed(d) !== typed(start)
}

/** The line without its target, if that is a transfer the context does not allow. */
export function dropTransfer(l: LineDraft, ctx: EntryContext): LineDraft {
  return l.target.kind !== 'transfer' ||
    (ctx.canTransfer?.(l.target.accountUid, ctx.currency) ?? true)
    ? l
    : { ...l, target: NO_TARGET, targetText: '' }
}

/**
 * The line with the target picked. An amount typed for the other side is dropped when the account
 * picked is not in the currency it was typed in.
 */
export function pickTarget(l: LineDraft, target: Target, ctx: EntryContext): LineDraft {
  const picked = { ...l, target, targetText: target.kind === 'none' ? '' : target.label }
  if (target.kind !== 'transfer') return picked
  const now = ctx.currencyOf(target.accountUid)
  return now === l.otherCurrency ? picked : { ...picked, otherCurrency: now, otherAmount: '' }
}

function otherCurrency(line: LineDraft, currency: string): string | undefined {
  if (line.target.kind !== 'transfer') return undefined
  return line.otherCurrency && line.otherCurrency !== currency ? line.otherCurrency : undefined
}

/** The currency of the other side of a line, when it needs its own amount; else undefined. */
export function needsOtherAmount(line: LineDraft, ctx: EntryContext): string | undefined {
  return otherCurrency(line, ctx.currency)
}

/** A category as a line's target, labelled with its path. */
function categoryTarget(uid: string, path: string[] | undefined, ctx: EntryContext): Target {
  return { kind: 'category', uid, label: (path ?? []).join(ctx.pathSeparator) }
}

type Entered = Pick<Draft, 'type' | 'incoming' | 'amount' | 'lines' | 'transfer' | 'ownText'>

/** An empty line that would replace a line, when the type changes between a transfer and another. */
function inPlaceOf(l: LineDraft): LineDraft {
  return { ...emptyLine(), uid: l.uid, memo: l.memo, classified: l.classified }
}

/** A draft whose only line is a transfer, as its type: a transfer, which has no other lines. */
export function asTransfer<T extends Entered>(d: T, ctx: RegisterContext): T {
  const [line] = d.lines
  if (!d.type || d.type === 'transfer' || d.lines.length > 1) return d
  if (line.target.kind !== 'transfer') return d
  const label = ctx.accountName(line.target.accountUid)
  return {
    ...d,
    type: 'transfer',
    incoming: d.type === 'in',
    ownText: undefined,
    transfer: { ...line, target: { ...line.target, label }, targetText: label },
    lines: [inPlaceOf(line)],
  }
}

/**
 * The type, amount and lines of a transaction, as typed; without the lines' uids when `copy` (for
 * a new transaction).
 */
function enteredFrom(t: TxnDetail, ctx: RegisterContext, copy: boolean): Entered {
  const direction = directionOf(t.amountCents)
  const incoming = direction === 'in'
  const type = typeNames(ctx.kind) && direction
  const lines = linesOf(t, ctx, copy, (cents) => signed(cents, { type, incoming }))
  const amount = formatAmountInput(
    signed(t.amountCents, { type, incoming }),
    ctx.minorUnits(ctx.currency),
    ctx.locale,
  )
  const transfer = lines.length === 1 ? inPlaceOf(lines[0]) : emptyLine()
  return asTransfer({ type, incoming: false, amount, lines, transfer, ownText: undefined }, ctx)
}

/** The lines of a transaction as typed text, with their amounts as `direct` gives them. */
function linesOf(
  t: TxnDetail,
  ctx: EntryContext,
  copy: boolean,
  direct: (cents: number) => number,
): LineDraft[] {
  const digits = ctx.minorUnits(ctx.currency)
  const lines = (t.splits ?? []).map((s): LineDraft => {
    let target: Target = NO_TARGET
    if (s.transferAccountUid) {
      target = {
        kind: 'transfer',
        accountUid: s.transferAccountUid,
        label: ctx.transferLabel(s.transferAccountUid),
      }
    } else if (s.categoryUid) {
      target = categoryTarget(s.categoryUid, s.categoryPath, ctx)
    }
    const line: LineDraft = {
      key: nextKey(),
      uid: copy ? undefined : s.uid,
      target,
      targetText: target.kind === 'none' ? '' : target.label,
      memo: s.memo ?? '',
      amount: formatAmountInput(direct(s.amountCents), digits, ctx.locale),
      otherAmount: '',
      otherCurrency: target.kind === 'transfer' ? ctx.currencyOf(target.accountUid) : undefined,
      classified: classifiedFrom(s.classifications, ctx.pathSeparator),
    }
    const other = otherCurrency(line, ctx.currency)
    return other && s.transferAmountCents != null
      ? {
          ...line,
          otherAmount: formatAmountInput(
            Math.abs(s.transferAmountCents),
            ctx.minorUnits(other),
            ctx.locale,
          ),
        }
      : line
  })
  return lines.length > 0 ? lines : [emptyLine()]
}

/**
 * A transaction read for editing, as a draft. The payee's name is the one the server read with the
 * transaction, so after a reload it is never the name of a payee the transaction no longer has.
 */
export function draftFromTxn(t: TxnDetail, ctx: RegisterContext): Draft {
  const payeeName = t.payeeName ?? ''
  return {
    uid: t.uid,
    version: t.version,
    postedOn: t.postedOn ?? '',
    number: t.number ?? '',
    payeeUid: t.payeeUid ?? undefined,
    payeeName: t.payeeUid ? payeeName : undefined,
    payeeText: t.payeeUid ? payeeName : '',
    memo: t.memo ?? '',
    currency: ctx.currency,
    clearedState: t.clearedState as TxnInput['clearedState'],
    voided: t.voided,
    classified: classifiedFrom(t.classifications, ctx.pathSeparator),
    ...enteredFrom(t, ctx, false),
  }
}

/**
 * A register row as a draft, only to be shown: of a split the row holds just how many lines there
 * are, and of a transfer not the amount in another currency.
 */
export function draftFromRow(r: RegisterRow, ctx: RegisterContext): Draft {
  const line = {
    uid: r.uid,
    amountCents: r.amountCents,
    categoryUid: r.categoryUid,
    categoryPath: r.categoryPath,
    transferAccountUid: r.transfer?.accountUid,
    investmentCash: false,
    classifications: [],
  }
  const splits = Array.from({ length: Math.max(1, r.splitCount) }, () => line)
  return {
    // A row has no classification values: the form reads the transaction for those.
    ...draftFromTxn({ ...r, imported: false, classifications: [], splits }, ctx),
    payeeText: r.payeeName ?? '',
  }
}

/**
 * Whether a new draft has no category, transfer or amount yet, so picking a payee may fill them.
 * Which end of a transfer this account is counts too, once it is chosen or being typed.
 */
export function canFill(d: Draft): boolean {
  if (d.type === 'transfer' && (d.incoming || d.ownText !== undefined)) return false
  const lines = entryLines(d)
  return !d.uid && !d.amount.trim() && lines.length === 1 && isBlankLine(lines[0])
}

/**
 * The draft with what the server gives for its payee: the type, category (or split, or transfer)
 * and amount of the payee's last transaction, or only a category. A type the user has chosen is
 * kept: of a last transaction of another type, only a category is taken. The same draft when there
 * is nothing.
 */
export function fillFrom(d: Draft, last: PayeeLast, ctx: RegisterContext): Draft {
  let target: Target = NO_TARGET
  let filled = d
  if (last.transaction) {
    const entered = enteredFrom(last.transaction, ctx, true)
    filled = keepingChosen(d, classifiedFrom(last.transaction.classifications, ctx.pathSeparator))
    if (!d.typePicked || entered.type === d.type)
      return chosenOverLines({ ...filled, ...entered }, d.classified)
    if (entered.lines.length === 1) {
      const [line] = entered.lines
      target = line.target
      // The line's own values count for the transaction, whose only line it is.
      filled = keepingChosen(d, overlaid(filled.classified, line.classified))
    }
  } else if (last.category?.uid) {
    target = categoryTarget(last.category.uid, last.category.path, ctx)
  }
  if (target.kind !== 'category' || d.type === 'transfer') return filled
  return { ...filled, lines: [pickTarget(filled.lines[0], target, ctx)] }
}

/** The draft with a fill's values, but for those the user has chosen. */
function keepingChosen(d: Draft, fill: Classified | undefined): Draft {
  return fill ? { ...d, classified: overlaid(fill, d.classified) } : d
}

/** A filled line's own value must not hide what the user chose for the transaction. */
function chosenOverLines(d: Draft, chosen: Classified | undefined): Draft {
  if (!chosen) return d
  const without = (line: LineDraft): LineDraft =>
    line.classified
      ? {
          ...line,
          classified: Object.fromEntries(
            Object.entries(line.classified).filter(([uid]) => chosen[uid] === undefined),
          ),
        }
      : line
  return { ...d, transfer: without(d.transfer), lines: d.lines.map(without) }
}

function amount(text: string, currency: string, ctx: EntryContext, field: string): number {
  const cents = parseAmount(text, ctx.minorUnits(currency), ctx.locale)
  if (cents === null) throw new ApiError('AMOUNT_INVALID', { field })
  return cents
}

/** The amount on a transfer's other side, which always goes the other way. */
function otherSide(cents: number, other: number): number {
  return cents > 0 && other !== 0 ? -Math.abs(other) : Math.abs(other)
}

/**
 * The request a draft makes, checked first so that typing errors are reported by field before
 * anything is sent. Throws an {@link ApiError} with a code and field, as the server would.
 */
export function toSave(d: Draft, ctx: EntryContext): Save {
  if (!d.postedOn) throw new ApiError('DATE_REQUIRED', { field: 'postedOn' })
  const typed = amount(d.amount, d.currency, ctx, 'amountCents')
  if (d.type && typed < 0) throw new ApiError('AMOUNT_NEGATIVE', { field: 'amountCents' })
  const total = signed(typed, d)
  if (d.type === 'transfer') {
    const { target, targetText } = d.transfer
    if (target.kind === 'none' || targetText !== target.label || d.ownText !== undefined) {
      throw new ApiError('TRANSFER_ACCOUNT_REQUIRED', { field: 'transferAccountUid' })
    }
  }
  const all = entryLines(d)
  const split = all.length > 1
  const lines = split ? all.filter((l) => !isBlankLine(l)) : all
  const splits = lines.map((l, i): TxnInput['splits'][number] => {
    if (l.target.kind === 'none' && l.targetText.trim()) {
      throw new ApiError('TARGET_UNKNOWN', { field: split ? `splits[${i}]` : 'categoryUid' })
    }
    const cents = split
      ? signed(amount(l.amount, d.currency, ctx, `splits[${i}].amountCents`), d)
      : total
    const other = otherCurrency(l, d.currency)
    const values = toAssigned(
      l.classified,
      split ? `splits[${i}].classifications` : 'classifications',
    )
    return {
      ...(values && { classifications: values }),
      uid: l.uid ?? null,
      amountCents: cents,
      categoryUid: l.target.kind === 'category' ? l.target.uid : null,
      memo: l.memo.trim() || null,
      transferAccountUid: l.target.kind === 'transfer' ? l.target.accountUid : null,
      transferAmountCents: other
        ? otherSide(
            cents,
            amount(
              l.otherAmount,
              other,
              ctx,
              split ? `splits[${i}].transferAmountCents` : 'transferAmountCents',
            ),
          )
        : null,
      transferCurrencyCode: other ?? null,
    }
  })
  if (splits.length === 0) throw new ApiError('SPLITS_DO_NOT_SUM')
  if (splits.reduce((sum, s) => sum + BigInt(s.amountCents), 0n) !== BigInt(total)) {
    throw new ApiError('SPLITS_DO_NOT_SUM')
  }

  const values = toAssigned(d.classified, 'classifications')
  const payeeText = d.payeeText.trim()
  const picked = d.payeeUid && payeeText === (d.payeeName ?? '').trim()
  return {
    uid: d.uid,
    version: d.version,
    input: {
      uid: d.uid ? null : (d.newUid ?? null),
      postedOn: d.postedOn,
      number: d.number.trim() || null,
      payeeUid: picked ? d.payeeUid : null,
      newPayeeName: !picked && payeeText ? payeeText : null,
      memo: d.memo.trim() || null,
      amountCents: total,
      currencyCode: d.currency,
      clearedState: d.clearedState,
      voided: d.voided,
      ...(values && { classifications: values }),
      splits,
    },
  }
}
