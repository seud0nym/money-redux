import { ApiError } from '../api/errors'
import { formatAmountInput, parseAmount } from '../lib/amount'
import type { MinorUnits } from '../lib/currency'
import { newUid } from '../lib/uid'
import type { CategoryKind, PayeeLast, Save, TxnDetail, TxnInput } from './useEntry'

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
  /** For a transfer to an account in another currency: the amount on its side. */
  otherAmount: string
  /** The other account's currency when it was picked or read: the one `otherAmount` is typed in. */
  otherCurrency?: string
}

/** A transaction as typed in the entry row. One line is the simple form; more is a split. */
export interface Draft {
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
  lines: LineDraft[]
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

export function emptyDraft(postedOn: string, currency: string): Draft {
  return {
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

export function kindOfAmount(text: string, ctx: EntryContext, kinds: KindBySign): CategoryKind {
  // A bill has no currency until there is an account.
  const cents = ctx.currency ? parseAmount(text, ctx.minorUnits(ctx.currency), ctx.locale) : null
  if (!cents) return kinds.blank
  if (cents > 0) return kinds.positive
  return kinds.positive === 'income' ? 'expense' : 'income'
}

/** A line with nothing typed in it, which a split drops. */
export function isBlankLine(l: LineDraft): boolean {
  return l.target.kind === 'none' && !l.targetText.trim() && !l.memo.trim() && !l.amount.trim()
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

/** The lines of a transaction as typed text, without their uids when `copy` (a new transaction). */
function linesOf(t: TxnDetail, ctx: EntryContext, copy: boolean): LineDraft[] {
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
      amount: formatAmountInput(s.amountCents, digits, ctx.locale),
      otherAmount: '',
      otherCurrency: target.kind === 'transfer' ? ctx.currencyOf(target.accountUid) : undefined,
    }
    const other = otherCurrency(line, ctx.currency)
    return other && s.transferAmountCents != null
      ? {
          ...line,
          otherAmount: formatAmountInput(s.transferAmountCents, ctx.minorUnits(other), ctx.locale),
        }
      : line
  })
  return lines.length > 0 ? lines : [emptyLine()]
}

/**
 * A transaction read for editing, as a draft. The payee's name is the one the server read with the
 * transaction, so after a reload it is never the name of a payee the transaction no longer has.
 */
export function draftFromTxn(t: TxnDetail, ctx: EntryContext): Draft {
  const payeeName = t.payeeName ?? ''
  const digits = ctx.minorUnits(ctx.currency)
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
    amount: formatAmountInput(t.amountCents, digits, ctx.locale),
    clearedState: t.clearedState as TxnInput['clearedState'],
    voided: t.voided,
    lines: linesOf(t, ctx, false),
  }
}

/** Whether a new draft has no category, transfer or amount yet, so picking a payee may fill them. */
export function canFill(d: Draft): boolean {
  return !d.uid && !d.amount.trim() && d.lines.length === 1 && isBlankLine(d.lines[0])
}

/**
 * The draft with what the server gives for its payee: the category (or split, or transfer) and
 * amount of the payee's last transaction, or only a category. The same draft when there is nothing.
 */
export function fillFrom(d: Draft, last: PayeeLast, ctx: EntryContext): Draft {
  const { transaction, category } = last
  if (transaction) {
    const digits = ctx.minorUnits(ctx.currency)
    return {
      ...d,
      amount: formatAmountInput(transaction.amountCents, digits, ctx.locale),
      lines: linesOf(transaction, ctx, true),
    }
  }
  if (category?.uid) {
    const target = categoryTarget(category.uid, category.path, ctx)
    return { ...d, lines: [pickTarget(d.lines[0], target, ctx)] }
  }
  return d
}

function amount(text: string, currency: string, ctx: EntryContext, field: string): number {
  const cents = parseAmount(text, ctx.minorUnits(currency), ctx.locale)
  if (cents === null) throw new ApiError('AMOUNT_INVALID', { field })
  return cents
}

/**
 * The request a draft makes, checked first so that typing errors are reported by field before
 * anything is sent. Throws an {@link ApiError} with a code and field, as the server would.
 */
export function toSave(d: Draft, ctx: EntryContext): Save {
  if (!d.postedOn) throw new ApiError('DATE_REQUIRED', { field: 'postedOn' })
  const total = amount(d.amount, d.currency, ctx, 'amountCents')
  const split = d.lines.length > 1
  const lines = split ? d.lines.filter((l) => !isBlankLine(l)) : d.lines
  const splits = lines.map((l, i): TxnInput['splits'][number] => {
    if (l.target.kind === 'none' && l.targetText.trim()) {
      throw new ApiError('TARGET_UNKNOWN', { field: split ? `splits[${i}]` : 'categoryUid' })
    }
    const cents = split ? amount(l.amount, d.currency, ctx, `splits[${i}].amountCents`) : total
    const other = otherCurrency(l, d.currency)
    return {
      uid: l.uid ?? null,
      amountCents: cents,
      categoryUid: l.target.kind === 'category' ? l.target.uid : null,
      memo: l.memo.trim() || null,
      transferAccountUid: l.target.kind === 'transfer' ? l.target.accountUid : null,
      transferAmountCents: other
        ? amount(
            l.otherAmount,
            other,
            ctx,
            split ? `splits[${i}].transferAmountCents` : 'transferAmountCents',
          )
        : null,
      transferCurrencyCode: other ?? null,
    }
  })
  if (splits.length === 0) throw new ApiError('SPLITS_DO_NOT_SUM')
  if (splits.reduce((sum, s) => sum + BigInt(s.amountCents), 0n) !== BigInt(total)) {
    throw new ApiError('SPLITS_DO_NOT_SUM')
  }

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
      splits,
    },
  }
}
