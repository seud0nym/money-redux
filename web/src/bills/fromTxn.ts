import { formatAmountInput } from '../lib/amount'
import { emptyLine, NO_TARGET } from '../register/draft'
import type { EntryContext, LineDraft, Target } from '../register/draft'
import type { AccountSummary } from '../register/pickers'
import type { TxnDetail } from '../register/useEntry'
import { newSchedule } from './scheduleDraft'
import type { BillType, ScheduleDraft } from './scheduleDraft'

/** The same day a month later, or that month's last day where it has no such day. */
function monthLater(isoDate: string): { startOn: string; monthDay: string } {
  const [y, m, d] = isoDate.split('-').map(Number)
  const last = new Date(Date.UTC(y, m + 1, 0))
  const day = Math.min(d, last.getUTCDate())
  last.setUTCDate(day)
  // A shorter month must not move the day of the months after it.
  return { startOn: last.toISOString().slice(0, 10), monthDay: day < d ? String(d) : '' }
}

/**
 * A new monthly schedule filled in from a transaction, first due a month after it. Money moved in
 * from another account that a schedule can post to becomes a transfer out of that one. A transfer
 * that a schedule cannot post is left for the user to choose.
 *
 * @param ctxFor what turns amounts into text, for an account
 */
export function scheduleFromTxn(
  txn: TxnDetail,
  accounts: AccountSummary[],
  ctxFor: (accountUid: string) => EntryContext,
): ScheduleDraft {
  const splits = txn.splits ?? []
  const own = txn.accountUid ?? ''
  const usable = (uid: string) => {
    const a = accounts.find((x) => x.uid === uid)
    return a !== undefined && a.kind !== 'investment' && !a.closed
  }
  const currency = ctxFor(own).currency
  const postsTo = (uid: string) => usable(uid) && ctxFor(uid).currency === currency
  const [only] = splits.length === 1 ? splits : []
  const other = only?.transferAccountUid
  const transfer = other != null && postsTo(other)
  const incoming = txn.amountCents > 0
  const type: BillType = transfer ? 'transfer' : incoming ? 'deposit' : 'bill'
  const accountUid = transfer && incoming ? other : own
  const toUid = transfer && incoming ? own : other
  const ctx = ctxFor(accountUid)
  // A schedule's amounts are typed positive in the direction of its type.
  const sign = type === 'deposit' || (type === 'transfer' && incoming) ? 1 : -1
  const text = (cents: number) =>
    formatAmountInput(cents === 0 ? 0 : cents * sign, ctx.minorUnits(ctx.currency), ctx.locale)

  const lines = splits.map((s): LineDraft => {
    let target: Target = NO_TARGET
    const to = transfer ? toUid : s.transferAccountUid
    if (to && postsTo(to)) {
      target = { kind: 'transfer', accountUid: to, label: ctx.transferLabel(to) }
    } else if (s.categoryUid) {
      const label = (s.categoryPath ?? []).join(ctx.pathSeparator)
      target = { kind: 'category', uid: s.categoryUid, label }
    }
    return {
      ...emptyLine(),
      target,
      targetText: target.kind === 'none' ? '' : target.label,
      memo: s.memo ?? '',
      amount: text(s.amountCents),
    }
  })
  const { startOn, monthDay } = monthLater(txn.postedOn ?? '')
  return {
    ...newSchedule(startOn),
    type,
    accountUid,
    currency: ctx.currency,
    payeeUid: txn.payeeUid ?? undefined,
    payeeName: txn.payeeUid ? (txn.payeeName ?? '') : undefined,
    payeeText: txn.payeeUid ? (txn.payeeName ?? '') : '',
    memo: txn.memo ?? '',
    amount: text(txn.amountCents),
    lines: lines.length > 0 ? lines : [emptyLine()],
    monthDay,
  }
}
