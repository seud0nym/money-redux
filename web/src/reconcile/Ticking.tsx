import { Alert, Button, Group, Modal, Paper, Stack, Text } from '@mantine/core'
import { useEffect, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { dateFormatter } from '../lib/date'
import { addCents, formatMoney } from '../lib/money'
import { isPastLimit } from '../lib/scaled'
import { NO_TARGET } from '../register/draft'
import type { EntryContext, Target } from '../register/draft'
import { TargetPicker } from '../register/pickers'
import type { AccountSummary } from '../register/pickers'
import { RegisterGrid } from '../register/RegisterGrid'
import { useEntryPanel } from '../register/useEntryPanel'
import { statementError } from './errors'
import classes from './Reconcile.module.css'
import { AutoBalanceResult } from './AutoBalanceResult'
import { RemoveStatement } from './RemoveStatement'
import { isCard, printed } from './statement'
import type { StatementAutoBalance, StatementDetail } from './statement'
import { useAutoBalance, useStatementAction } from './useStatements'
import { useTicks } from './useTicks'

/** The second screen: tick off what is on the statement until the difference is zero. */
export function Ticking({
  accountUid,
  kind,
  detail,
  ctx,
  accounts,
  onDetails,
  onPostpone,
  onFinished,
  onDiscarded,
}: {
  accountUid: string
  kind: string | undefined
  detail: StatementDetail
  ctx: EntryContext
  accounts: AccountSummary[]
  onDetails: () => void
  onPostpone: () => void
  onFinished: (uid: string) => void
  onDiscarded: () => void
}) {
  const { t } = useTranslation()
  const statement = detail.statement!
  const uid = statement.uid ?? ''
  const card = isCard(kind)
  const digits = ctx.minorUnits(ctx.currency)
  const gridRef = useRef<HTMLDivElement>(null)
  const ticks = useTicks(accountUid, uid)
  const action = useStatementAction(accountUid)
  const auto = useAutoBalance(accountUid)
  // The last auto-balance answer, for the statement and transactions it was made of; and the answer ticked.
  const [suggestion, setSuggestion] = useState<Suggestion>()
  const [goTo, setGoTo] = useState<{ uid: string }>()
  const [adjusting, setAdjusting] = useState(false)
  const [discarding, setDiscarding] = useState(false)
  // Reached from below the first screen's fields: show the figures and the list from the top.
  useEffect(() => {
    document.documentElement.scrollTop = 0
  }, [])

  const transactions = detail.transactions ?? []
  const rows = transactions.map((r) => r.transaction!)
  const panel = useEntryPanel(accountUid, gridRef, rows, { startDate: statement.statementOn })
  const tickedOnServer = new Set(
    transactions.filter((r) => r.ticked).map((r) => r.transaction?.uid),
  )
  const isTicked = (rowUid: string) => ticks.pending.get(rowUid) ?? tickedOnServer.has(rowUid)

  const money = (cents: bigint | number) => formatMoney(cents, ctx.currency, digits, ctx.locale)
  const shown = (cents: bigint | number) => money(printed(cents, card))
  // Ticks sent meanwhile would be refused: auto-balance moves the statement's version on.
  const waiting = ticks.pending.size > 0 || auto.isPending
  // An answer is of the figures and transactions there were: a change to either makes it old.
  const current = suggestion?.basis === basisOf(detail) ? suggestion : undefined
  const picked = current?.picked
  const leftOut = new Set(picked === undefined ? [] : current?.result.answers?.[picked]?.leftOut)
  const balanced = statement.differenceCents === 0
  const openingOff = detail.openingDifferenceCents ?? 0
  const adjustment = detail.adjustment
  // An adjustment entered before is changed, not added to, so it is left out. Worked out from the amounts, as the
  // server does: the difference with the old one in it may be too large to have been read exactly.
  const adjustmentCents = transactions
    .filter((r) => r.ticked && r.transaction?.uid !== adjustment?.transactionUid)
    .reduce(
      (sum, r) => addCents(sum, -r.transaction!.amountCents),
      addCents(statement.closingBalanceCents, -statement.openingBalanceCents),
    )

  /** The first transaction left out, in the list's order, is brought into view. */
  function show(uids: string[]) {
    const first = rows.find((r) => uids.includes(r.uid ?? ''))
    if (first?.uid) setGoTo({ uid: first.uid })
  }

  function autoBalance() {
    setSuggestion(undefined)
    // Not mutate's callbacks, as for finishing. A failure shows from the mutation itself.
    auto.mutateAsync({ uid, version: statement.version }).then((result) => {
      const picked = result.outcome === 'ticked' ? 0 : undefined
      setSuggestion({ result, basis: basisOf(result.detail!), picked })
      if (picked !== undefined) {
        show(result.answers?.[picked]?.leftOut ?? [])
        // The button goes away once the difference is zero: the list takes the focus.
        gridRef.current?.focus()
      }
    }, noop)
  }

  /** Ticks everything up to the statement date, and the fees and interest, but what is left out. */
  function pick(index: number) {
    const out = current?.result.answers?.[index]?.leftOut ?? []
    const entered = [detail.fee?.transactionUid, detail.interest?.transactionUid]
    const changes = new Map<string, boolean>()
    for (const r of rows) {
      const rowUid = r.uid ?? ''
      const wanted =
        !out.includes(rowUid) &&
        ((r.postedOn ?? '') <= (statement.statementOn ?? '') || entered.includes(rowUid))
      if (wanted !== isTicked(rowUid)) changes.set(rowUid, wanted)
    }
    ticks.setTicks(changes)
    setSuggestion((s) => s && { ...s, picked: index })
    show(out)
  }

  function finish() {
    // Not mutate's callbacks: the finished statement's ticks are gone before they would run.
    // A failure shows from the mutation itself.
    action
      .mutateAsync({ type: 'finish', uid, version: statement.version })
      .then(() => onFinished(uid), noop)
  }

  const figures: [string, string][] = [
    [t('reconcile.details.statementOn'), dateFormatter(ctx.locale)(statement.statementOn ?? '')],
    [t('reconcile.opening'), shown(statement.openingBalanceCents)],
    [t('reconcile.closing'), shown(statement.closingBalanceCents)],
    [
      t('reconcile.ticked', {
        count: statement.tickedCount,
        number: new Intl.NumberFormat(ctx.locale).format(statement.tickedCount),
      }),
      shown(statement.tickedCents),
    ],
  ]

  return (
    <div className={classes.ticking}>
      <div className={classes.side}>
        <Paper withBorder p="xs" className={classes.figures}>
          <Stack gap="xs">
            <dl>
              {figures.map(([name, value]) => (
                <div key={name} className={classes.pair}>
                  <dt>{name}</dt>
                  <dd>{value}</dd>
                </div>
              ))}
              <div className={classes.pair}>
                <dt>
                  <strong>{t('reconcile.difference')}</strong>
                </dt>
                <dd role="status" aria-label={t('reconcile.difference')}>
                  <strong>{shown(statement.differenceCents)}</strong>
                </dd>
              </div>
            </dl>
            {openingOff !== 0 && (
              <Text size="sm" c="dimmed">
                {t('reconcile.openingDiffers', {
                  difference: money(Math.abs(openingOff)),
                  reconciled: shown(addCents(statement.openingBalanceCents, -openingOff)),
                })}
              </Text>
            )}
          </Stack>
        </Paper>
        <Stack gap="xs">
          <Group gap="xs">
            <Button
              size="xs"
              disabled={!balanced || waiting}
              loading={action.isPending && action.variables?.type === 'finish'}
              onClick={finish}
            >
              {t('reconcile.finish')}
            </Button>
            {!balanced && (
              <Button
                size="xs"
                variant="default"
                disabled={ticks.pending.size > 0}
                loading={auto.isPending}
                onClick={autoBalance}
              >
                {t('reconcile.auto.button')}
              </Button>
            )}
            {!balanced && (
              <Button
                size="xs"
                variant="default"
                // The server takes no adjustment past the limit: the details must be put right.
                disabled={waiting || isPastLimit(adjustmentCents)}
                onClick={() => setAdjusting(true)}
              >
                {t('reconcile.adjust.button')}
              </Button>
            )}
            <Button size="xs" variant="default" onClick={onDetails} disabled={waiting}>
              {t('reconcile.changeDetails')}
            </Button>
            <Button size="xs" variant="default" onClick={onPostpone} disabled={auto.isPending}>
              {t('reconcile.postpone')}
            </Button>
            <Button
              size="xs"
              variant="default"
              color="red"
              disabled={waiting}
              onClick={() => setDiscarding(true)}
            >
              {t('reconcile.discard.button')}
            </Button>
          </Group>
          {current && (
            <AutoBalanceResult
              result={current.result}
              picked={current.picked}
              rows={rows}
              money={money}
              locale={ctx.locale}
              disabled={waiting}
              onPick={pick}
            />
          )}
          {auto.isError && <Alert color="red">{statementError(t, auto.error)}</Alert>}
          {ticks.error !== undefined && <Alert color="red">{statementError(t, ticks.error)}</Alert>}
          {action.isError && action.variables?.type === 'finish' && (
            <Alert color="red">{statementError(t, action.error)}</Alert>
          )}
        </Stack>
      </div>
      <div className={classes.list}>
        <RegisterGrid
          key={uid}
          rows={rows}
          kind={kind ?? ''}
          currency={ctx.currency}
          digits={digits}
          locale={ctx.locale}
          landing="start"
          hasPrevious={false}
          hasNext={false}
          loading={false}
          loadPrevious={noop}
          loadNext={noop}
          onSelect={panel.select}
          onEdit={panel.edit}
          onDelete={panel.remove}
          gridRef={gridRef}
          goTo={goTo}
          tick={{
            isTicked: (r) => isTicked(r.uid ?? ''),
            toggle: (r) => {
              if (!auto.isPending) ticks.setTick(r.uid ?? '', !isTicked(r.uid ?? ''))
            },
            isLeftOut: (r) => leftOut.has(r.uid ?? '') && !isTicked(r.uid ?? ''),
          }}
        />
        {rows.length === 0 && <Text c="dimmed">{t('reconcile.nothing')}</Text>}
        <Text size="xs" c="dimmed">
          {t('reconcile.hint')}
        </Text>
        {panel.element}
      </div>
      {adjusting && (
        <Adjustment
          body={t(
            !adjustment
              ? 'reconcile.adjust.body'
              : adjustmentCents === 0n
                ? 'reconcile.adjust.remove'
                : 'reconcile.adjust.change',
            {
              amount: money(adjustmentCents),
              date: dateFormatter(ctx.locale)(statement.statementOn ?? ''),
            },
          )}
          ctx={ctx}
          detail={detail}
          pending={action.isPending}
          error={action.isError && action.variables?.type === 'adjust' ? action.error : undefined}
          onEnter={(categoryUid) =>
            action.mutate(
              { type: 'adjust', uid, version: statement.version, categoryUid },
              { onSuccess: () => setAdjusting(false) },
            )
          }
          onClose={() => {
            setAdjusting(false)
            action.reset()
          }}
        />
      )}
      {discarding && (
        <RemoveStatement
          statement={statement}
          accountUid={accountUid}
          accounts={accounts}
          onClose={() => setDiscarding(false)}
          onRemoved={onDiscarded}
        />
      )}
    </div>
  )
}

interface Suggestion {
  result: StatementAutoBalance
  basis: string
  picked: number | undefined
}

/** What an auto-balance answer depends on, and ticking does not change. */
function basisOf(detail: StatementDetail): string {
  const s = detail.statement!
  const transactions = (detail.transactions ?? [])
    .map((r) => r.transaction!)
    .map((x) => `${x.uid} ${x.postedOn} ${x.amountCents}`)
  return [
    s.statementOn,
    s.openingBalanceCents,
    s.closingBalanceCents,
    detail.fee?.transactionUid,
    detail.interest?.transactionUid,
    ...transactions,
  ].join()
}

/** For reads there are none of (the whole list is read at once), and errors shown elsewhere. */
function noop() {}

/** Asks for the category of the adjustment that brings the difference to zero. */
function Adjustment({
  body,
  ctx,
  detail,
  pending,
  error,
  onEnter,
  onClose,
}: {
  body: string
  ctx: EntryContext
  detail: StatementDetail
  pending: boolean
  error: unknown
  onEnter: (categoryUid: string) => void
  onClose: () => void
}) {
  const { t } = useTranslation()
  // A statement has one adjustment: entering it again changes it, so its category is offered.
  const [picked, setPicked] = useState<{ target: Target; text: string }>(() => {
    const e = detail.adjustment
    const label = (e?.categoryPath ?? []).join(ctx.pathSeparator)
    return e?.categoryUid
      ? { target: { kind: 'category', uid: e.categoryUid, label }, text: label }
      : { target: NO_TARGET, text: '' }
  })
  const categoryUid = picked.target.kind === 'category' ? picked.target.uid : undefined

  function submit(e: FormEvent) {
    e.preventDefault()
    if (categoryUid && !pending) onEnter(categoryUid)
  }

  return (
    <Modal
      opened
      onClose={onClose}
      title={t('reconcile.adjust.title')}
      closeButtonProps={{ 'aria-label': t('register.entry.close') }}
    >
      <form onSubmit={submit}>
        <Stack>
          <Text size="sm">{body}</Text>
          <TargetPicker
            label={t('reconcile.details.category')}
            data-autofocus
            text={picked.text}
            target={picked.target}
            ctx={ctx}
            accounts={[]}
            newKind="expense"
            onText={(text) =>
              setPicked((p) => ({
                text,
                target:
                  p.target.kind === 'category' && text === p.target.label ? p.target : NO_TARGET,
              }))
            }
            onPick={(target) =>
              setPicked({ target, text: target.kind === 'none' ? '' : target.label })
            }
          />
          {error !== undefined && <Alert color="red">{statementError(t, error)}</Alert>}
          <Group justify="end">
            <Button variant="default" onClick={onClose}>
              {t('register.entry.cancel')}
            </Button>
            <Button type="submit" disabled={!categoryUid} loading={pending}>
              {t('reconcile.adjust.enter')}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  )
}
