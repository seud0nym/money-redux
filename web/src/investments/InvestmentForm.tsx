import {
  Alert,
  Button,
  Group,
  Loader,
  NativeSelect,
  Paper,
  Stack,
  Text,
  TextInput,
  Title,
} from '@mantine/core'
import { useEffect, useRef, useState } from 'react'
import type { FormEvent, KeyboardEvent, ReactNode, Ref } from 'react'
import { useTranslation } from 'react-i18next'
import type { components } from '../api/schema'
import { errorText } from '../api/errors'
import { useUnsaved } from '../app/unsaved'
import { formatMoney } from '../lib/money'
import entryClasses from '../register/Entry.module.css'
import { reconciledChange, ReconciledModal } from '../register/reconciled'
import type { ReconciledChange } from '../register/reconciled'
import { isStale } from '../register/useEntry'
import { activityOf, ENTERED } from './activities'
import type { Figure } from './activities'
import { cashChoices } from './cashLedgers'
import {
  chosenSecurity,
  draftFromDetail,
  draftFromInvestmentRow,
  followAccount,
  inOtherCurrency,
  isInvestmentChanged,
  settle,
  toInvestmentSave,
} from './entryDraft'
import type { FigureContext, InvestmentDraft, InvestmentSave } from './entryDraft'
import classes from './InvestmentForm.module.css'
import { SecurityPicker } from './SecurityPicker'
import { activityName } from './txnText'
import { useInvestmentTxn, useRefreshInvestments, useSaveInvestmentTxn } from './useInvestmentTxns'
import type { InvestmentTxn } from './useInvestmentTxns'

type Account = components['schemas']['AccountSummary']

/** What the form knows of the account and the book. */
export interface InvestmentContext extends FigureContext {
  account: Account
  /** Every account. */
  accounts: Account[]
}

/** The top of the form: what it holds, and the buttons that change that. */
function Head({
  title,
  onNew,
  onEdit,
}: {
  title: string
  onNew?: () => void
  onEdit?: () => void
}) {
  const { t } = useTranslation()
  return (
    <div className={entryClasses.head}>
      <Title order={2} size="h5">
        {title}
      </Title>
      <Group gap="xs" className={entryClasses.buttons}>
        <Button size="xs" variant="default" disabled={!onNew} onClick={onNew}>
          {t('register.entry.new')}
        </Button>
        <Button size="xs" variant="default" disabled={!onEdit} onClick={onEdit}>
          {t('register.entry.edit')}
        </Button>
      </Group>
    </div>
  )
}

/** What changes the fields; without it they are read only. */
interface Changes {
  /** While a save is on its way: it would lose what is typed, so nothing can be. */
  saving: boolean
  update: (change: (d: InvestmentDraft) => InvestmentDraft) => void
  /** Told as a figure takes the focus, and as it loses it. */
  onFigure: (figure: Figure, focused: boolean) => void
}

/** The fields of an investment transaction that its activity has, in the order Tab goes through them. */
function Fields({
  draft: d,
  ctx,
  changes,
  dateRef,
  other,
  mark = '',
}: {
  draft: InvestmentDraft
  ctx: InvestmentContext
  changes?: Changes
  dateRef?: Ref<HTMLInputElement>
  /** Of one only shown: the name of the account at its other side. */
  other?: string
  /** Of one only shown: what follows its quantity and price. */
  mark?: string
}) {
  const { t } = useTranslation()
  const activity = activityOf(d.activity)
  // Read only rather than disabled while saving: the field in use keeps the focus.
  const readOnly = !changes || changes.saving

  function text(field: 'postedOn' | 'memo' | Figure) {
    return {
      value: d[field],
      readOnly,
      onChange: (e: { currentTarget: HTMLInputElement }) => {
        const { value } = e.currentTarget
        changes?.update((now) => ({ ...now, [field]: value }))
      },
    }
  }

  function security() {
    const label = t('investments.txns.column.investment')
    if (!changes) return <TextInput label={label} value={d.securityText} readOnly />
    return (
      <SecurityPicker
        label={label}
        text={d.securityText}
        picked={d.security}
        readOnly={readOnly}
        currency={d.currency}
        onText={(securityText) => changes.update((now) => ({ ...now, securityText }))}
        onPick={(picked) =>
          changes.update((now) =>
            settle({ ...now, security: picked, securityText: picked.name }, 'security', ctx),
          )
        }
      />
    )
  }

  function kind() {
    const label = t('investments.txns.column.activity')
    if (!changes) return <TextInput label={label} value={activityName(t, d.activity)} readOnly />
    return (
      <NativeSelect
        label={label}
        value={d.activity}
        data={ENTERED.map((code) => ({ value: code, label: activityName(t, code) }))}
        onChange={(e) => {
          const { value } = e.currentTarget
          changes.update((now) => settle({ ...now, activity: value }, 'commission', ctx))
        }}
      />
    )
  }

  function account() {
    if (!activity.other) return null
    const label = t(`investments.txns.${activity.other}`)
    if (!changes) return <TextInput label={label} value={other ?? ''} readOnly />
    const { account: own, accounts } = ctx
    return (
      <NativeSelect
        label={label}
        value={d.cashUid}
        data={[
          ...(d.cashUid
            ? []
            : [{ value: '', label: d.stored ? t('investments.entry.noAccount') : '' }]),
          ...cashChoices(own, accounts, d.cashUid).map((a) => ({
            value: a.uid ?? '',
            label: a.uid === own.uid ? t('investments.ownCash') : (a.name ?? ''),
          })),
        ]}
        onChange={(e) => {
          const cashUid = e.currentTarget.value
          changes.update((now) => ({ ...now, cashUid }))
        }}
      />
    )
  }

  function figure(which: Figure) {
    const currency = chosenSecurity(d)?.currency
    const label =
      which === 'commission'
        ? t('investments.txns.commission')
        : which === 'price' && currency && inOtherCurrency(d)
          ? t('investments.entry.priceIn', { currency })
          : t(`investments.txns.column.${which}`)
    const { value, ...rest } = text(which)
    const marked = which === 'quantity' || which === 'price' ? mark : ''
    return (
      <TextInput
        key={which}
        className={`${classes.figure} ${classes[which]}`}
        label={label}
        inputMode="decimal"
        value={value && value + marked}
        {...rest}
        onFocus={() => changes?.onFigure(which, true)}
        onBlur={() => changes?.onFigure(which, false)}
      />
    )
  }

  return (
    <div className={classes.fields} data-shown={!changes || undefined}>
      <div className={classes.words}>
        <TextInput
          ref={dateRef}
          type="date"
          label={t('investments.txns.column.date')}
          {...text('postedOn')}
        />
        {security()}
        {kind()}
        {account()}
      </div>
      <TextInput className={classes.memo} label={t('investments.txns.memo')} {...text('memo')} />
      {activity.figures.map(figure)}
    </div>
  )
}

export interface InvestmentFormProps {
  initial: InvestmentDraft
  ctx: InvestmentContext
  /** Called after a save, with the draft it came from. */
  onSaved: (draft: InvestmentDraft) => void
  /** Esc or Cancel. */
  onCancel: () => void
  /** Shown when editing: asks to delete the transaction. */
  onDelete?: () => void
  /** When editing: reads the transaction again, discarding what was typed. */
  onReload?: () => void
  /** Focus the date when shown; `idle` only if nothing on the page has the focus, and without scrolling. */
  autoFocus?: boolean | 'idle'
  /** Told whether anything is typed that closing the form would lose. */
  onDirty?: (dirty: boolean) => void
}

/**
 * The form under an investment account's transactions: a new one, or the one being edited. Its
 * fields follow the activity. Tab moves through them, Enter saves and Esc cancels. Every figure is
 * typed without a sign, and of quantity, price and total one is worked out from the others.
 */
export function InvestmentForm({
  initial,
  ctx,
  onSaved,
  onCancel,
  onDelete,
  onReload,
  autoFocus,
  onDirty,
}: InvestmentFormProps) {
  const { t } = useTranslation()
  const { account, accounts, minorUnits, locale } = ctx
  const [start] = useState(initial)
  const [draft, setDraft] = useState(start)
  const [error, setError] = useState<unknown>()
  // The save refused because it changes reconciled transactions, while the user is asked.
  const [asking, setAsking] = useState<{ request: InvestmentSave; change: ReconciledChange }>()
  const save = useSaveInvestmentTxn(account.uid ?? '')
  // An amount typed keeps the currency it was typed in, for the server to refuse.
  const current = followAccount(draft, account.currency ?? '')
  if (current !== draft) setDraft(current)
  const dateRef = useRef<HTMLInputElement>(null)
  // The figure that has the focus, and what it was then.
  const typing = useRef<{ figure: Figure; was: string }>(undefined)

  useEffect(() => {
    if (!autoFocus) return
    const idle = autoFocus === 'idle'
    if (idle && document.activeElement !== document.body) return
    dateRef.current?.focus({ preventScroll: idle })
  }, [autoFocus])

  const dirty = isInvestmentChanged(draft, start)
  useUnsaved(dirty)
  useEffect(() => {
    onDirty?.(dirty)
    return () => onDirty?.(false)
  }, [dirty, onDirty])

  /** The draft with the others in step with the figure being typed, if that has changed. */
  function settled(): InvestmentDraft {
    const at = typing.current
    if (!at || draft[at.figure] === at.was) return draft
    return settle(draft, at.figure, ctx)
  }

  function submit(e: FormEvent) {
    e.preventDefault()
    if (save.isPending) return
    const whole = settled()
    setDraft(whole)
    if (typing.current) typing.current.was = whole[typing.current.figure]
    let request
    try {
      request = toInvestmentSave(whole, ctx)
    } catch (err) {
      setError(err)
      return
    }
    send(request)
  }

  function send(request: InvestmentSave) {
    setError(undefined)
    save.mutate(request, {
      onSuccess: () => onSaved(draft),
      onError: (err) => {
        const change = reconciledChange(err)
        setAsking(change && { request, change })
        if (!change) setError(err)
      },
    })
  }

  function onKeyDown(e: KeyboardEvent<HTMLFormElement>) {
    if (e.key !== 'Escape') return
    // Esc in an open picker closes its list; only then does a second Esc cancel.
    if ((e.target as HTMLElement).hasAttribute('data-expanded')) return
    e.preventDefault()
    onCancel()
  }

  const { stored } = draft
  const title = t(stored ? 'investments.entry.editTitle' : 'investments.entry.newTitle')
  const accrued =
    stored && (draft.activity === 'buy' || draft.activity === 'sell')
      ? stored.accruedInterestCents
      : 0
  let note = t('investments.entry.hint')
  if (draft.workedOut) note = t(`investments.entry.workedOut.${draft.workedOut}`)
  else if (activityOf(draft.activity).figures.includes('price') && inOtherCurrency(draft)) {
    note = t('investments.entry.otherCurrency')
  }

  return (
    <Paper withBorder p="xs">
      <form aria-label={title} onSubmit={submit} onKeyDown={onKeyDown}>
        <Stack gap={6}>
          <Head title={title} />
          <Fields
            draft={draft}
            ctx={ctx}
            dateRef={dateRef}
            changes={{
              saving: save.isPending,
              update: (change) => {
                if (!save.isPending) setDraft(change)
              },
              onFigure: (figure, focused) => {
                if (focused) typing.current = { figure, was: draft[figure] }
                else {
                  setDraft(settled())
                  typing.current = undefined
                }
              },
            }}
          />
          {error !== undefined && (
            <Alert color="red">
              <Group justify="space-between">
                <Text size="sm">{errorText(t, error)}</Text>
                {onReload && isStale(error) && (
                  <Button size="xs" variant="default" onClick={onReload}>
                    {t('register.entry.reload')}
                  </Button>
                )}
              </Group>
            </Alert>
          )}
          <Foot
            state={stored}
            note={
              accrued
                ? `${t('investments.entry.accrued', {
                    amount: formatMoney(
                      accrued,
                      draft.currency,
                      minorUnits(draft.currency),
                      locale,
                    ),
                  })} ${note}`
                : note
            }
          >
            <Group gap="xs">
              {save.isPending && <Loader size="xs" aria-label={t('register.entry.saving')} />}
              {onDelete && (
                <Button variant="default" color="red" onClick={onDelete}>
                  {t('register.entry.delete')}
                </Button>
              )}
              <Button variant="default" onClick={onCancel}>
                {t('register.entry.cancel')}
              </Button>
              <Button type="submit">{t('register.entry.save')}</Button>
            </Group>
          </Foot>
        </Stack>
      </form>
      <ReconciledModal
        change={asking?.change}
        accounts={accounts}
        pending={save.isPending}
        onCancel={() => setAsking(undefined)}
        onConfirm={() =>
          asking && send({ ...asking.request, confirmReconciled: asking.change.confirm })
        }
      />
    </Paper>
  )
}

/** The foot of the form: the transaction's state, a note and the buttons. */
function Foot({
  state,
  note,
  children,
}: {
  state?: { clearedState?: string; voided: boolean }
  note: string
  children?: ReactNode
}) {
  const { t } = useTranslation()
  const mark = state && (state.voided ? 'void' : (state.clearedState ?? 'uncleared'))
  return (
    <Group justify="space-between" className={entryClasses.foot}>
      <Group gap="md">
        {mark && (
          <Text size="sm">
            {t('investments.entry.status', {
              state:
                mark === 'uncleared'
                  ? t('investments.txns.uncleared')
                  : t(`register.state.${mark}.name`, { defaultValue: mark }),
            })}
          </Text>
        )}
        <Text size="xs" c="dimmed" role="status">
          {note}
        </Text>
      </Group>
      {children}
    </Group>
  )
}

export interface EditInvestmentProps extends Omit<
  InvestmentFormProps,
  'initial' | 'onDelete' | 'onReload'
> {
  uid: string
  /** The account that the cash starts in, if the activity becomes one that has cash. */
  cashUid: string
  /** Asks to delete the transaction, at the version the editor read. */
  onDelete: (version: number) => void
}

/** The form editing an existing transaction, which it reads first. */
export function EditInvestment({
  uid,
  cashUid,
  ctx,
  onCancel,
  onDelete,
  ...rest
}: EditInvestmentProps) {
  const { t } = useTranslation()
  const txn = useInvestmentTxn(uid)
  const refresh = useRefreshInvestments()
  // The draft is made once, when the transaction arrives; later reads do not reset the typing.
  // A reload, asked for after a stale save, drops it and reads again: the form starts afresh.
  const [initial, setInitial] = useState<InvestmentDraft>()
  const [reloading, setReloading] = useState(false)
  if (txn.data && !txn.isError && !initial && !reloading) {
    setInitial(draftFromDetail(txn.data, cashUid, ctx))
  }

  async function reload() {
    setReloading(true)
    setInitial(undefined)
    refresh()
    await txn.refetch()
    setReloading(false)
  }

  if (initial?.stored) {
    const { version } = initial.stored
    return (
      <InvestmentForm
        initial={initial}
        ctx={ctx}
        onCancel={onCancel}
        onDelete={() => onDelete(version)}
        onReload={() => void reload()}
        {...rest}
      />
    )
  }
  if (txn.isError) {
    return (
      <Alert color="red">
        <Group justify="space-between">
          <Text size="sm">{errorText(t, txn.error)}</Text>
          <Button size="xs" variant="default" onClick={onCancel}>
            {t('register.entry.cancel')}
          </Button>
        </Group>
      </Alert>
    )
  }
  return <Loader aria-label={t('register.entry.loading')} />
}

/** The form showing the transaction selected in the list, read only. */
export function ViewInvestment({
  row,
  currency,
  ctx,
  onNew,
  onEdit,
}: {
  row: InvestmentTxn
  currency: string
  ctx: InvestmentContext
  /** Starts a new transaction. */
  onNew: () => void
  onEdit: () => void
}) {
  const { t } = useTranslation()
  const title = t('register.entry.viewTitle')
  const { entered } = activityOf(row.activity ?? '')
  const side = row.cash ?? row.transfer
  return (
    <Paper withBorder p="xs">
      <form aria-label={title} onSubmit={(e) => e.preventDefault()}>
        <Stack gap={6}>
          <Head title={title} onNew={onNew} onEdit={entered ? onEdit : undefined} />
          <Fields
            draft={draftFromInvestmentRow(row, currency, ctx)}
            ctx={ctx}
            other={
              side?.accountUid === ctx.account.uid ? t('investments.ownCash') : side?.accountName
            }
            mark={row.splitAdjusted ? t('investments.txns.splitMark') : ''}
          />
          <Foot
            state={row}
            note={t(entered ? 'investments.entry.viewHint' : 'investments.entry.readOnly')}
          />
        </Stack>
      </form>
    </Paper>
  )
}
