import { Alert, Button, Checkbox, Group, Loader, Paper, Stack, Text } from '@mantine/core'
import { useEffect, useMemo, useRef, useState } from 'react'
import type { FormEvent, KeyboardEvent, ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { useUnsaved } from '../app/unsaved'
import { errorText } from '../api/errors'
import {
  asTransfer,
  canFill,
  draftFromRow,
  draftFromTxn,
  fillFrom,
  followEntry,
  isChanged,
  kindsOf,
  pickAccount,
  toSave,
} from './draft'
import { classifiedFrom, overlaid } from './classified'
import { ClassificationsFailed } from './ClassificationFields'
import { CommonMenu } from './CommonMenu'
import type { Draft, RegisterContext } from './draft'
import classes from './Entry.module.css'
import { EntryFields, EntryHead } from './EntryFields'
import type { AccountSummary } from './pickers'
import { reconciledChange, ReconciledModal } from './reconciled'
import type { ReconciledChange } from './reconciled'
import { SplitEditor } from './SplitEditor'
import { focusType } from './TypeSelector'
import {
  isStale,
  readLast,
  useClassifications,
  useRefresh,
  useSaveTxn,
  useShownTxn,
  useTxn,
} from './useEntry'
import type { PayeeItem, Save, TxnDetail } from './useEntry'
import type { RegisterRow } from './useRegister'

export interface EntryFormProps {
  initial: Draft
  ctx: RegisterContext
  accounts: AccountSummary[]
  /** Called after a save, with what was saved and the draft it came from. */
  onSaved: (saved: TxnDetail, draft: Draft) => void
  /**
   * With it, a Make recurring box: once the transaction is saved, this is called with its uid
   * instead of `onSaved`.
   */
  onRecur?: (txnUid: string) => void
  /** Esc or Cancel. */
  onCancel: () => void
  /** Shown when editing: asks to delete the transaction. */
  onDelete?: () => void
  /**
   * When editing: reads the transaction again, discarding what was typed. Offered when a save is
   * refused because the transaction changed elsewhere after it was read.
   */
  onReload?: () => void
  /**
   * Focus when shown: the type of a new transaction, else the date. `idle` only if nothing on the
   * page has the focus, and without scrolling to it.
   */
  autoFocus?: boolean | 'idle'
  /** Told whether anything is typed that closing the form would lose. */
  onDirty?: (dirty: boolean) => void
  /** Open the split editor at once. */
  startSplit?: boolean
  /** The button of the transaction's menu, put beside New and Edit. */
  options?: ReactNode
}

/**
 * The entry row under the register: a new transaction, or the one being edited. Tab moves through
 * the fields, Enter saves and Esc cancels. Amounts are typed without a sign, which the type gives.
 * Picking a payee for a new transaction fills in the type, category (or split, or transfer) and
 * amount of its last transaction in this account, or what the server finds instead: its last one in
 * another account, or only a category.
 */
export function EntryForm({
  initial,
  ctx: live,
  accounts,
  onSaved,
  onRecur,
  onCancel,
  onDelete,
  onReload,
  autoFocus,
  onDirty,
  startSplit = false,
  options,
}: EntryFormProps) {
  const { t } = useTranslation()
  const [start] = useState(initial)
  const [draft, setDraft] = useState(start)
  const [error, setError] = useState<unknown>()
  const [splitOpen, setSplitOpen] = useState(startSplit)
  const [recurring, setRecurring] = useState(false)
  const recur = recurring ? onRecur : undefined
  // The save refused because it changes reconciled transactions, while the user is asked.
  const [asking, setAsking] = useState<{ request: Save; change: ReconciledChange }>()
  const save = useSaveTxn(live.accountUid)
  const classifications = useClassifications()
  const classificationList = classifications.data ?? []
  // An amount typed keeps the currency it was typed in, even once the account is in another: the
  // server then refuses it, rather than taking the number in the new currency.
  const current = followEntry(draft, live)
  if (current !== draft) setDraft(current)
  const ctx = useMemo(() => ({ ...live, currency: draft.currency }), [live, draft.currency])
  const dateRef = useRef<HTMLInputElement>(null)
  const typeRef = useRef<HTMLDivElement>(null)
  // Counts payee picks and changes, so that a payee's fill that arrives after
  // another pick or a different name is dropped.
  const pending = useRef(0)
  // The draft as last rendered, for answers that arrive after more typing.
  const latest = useRef(draft)
  useEffect(() => {
    latest.current = draft
  }, [draft])
  const pickedName = useRef(initial.payeeUid ? initial.payeeName : undefined)
  // While a save is on its way nothing typed or picked is taken: what follows the save would
  // lose it. A payee fill needs no such check, as a draft that can be sent no longer takes one.
  const saving = save.isPending
  const update = (change: (d: Draft) => Draft) => {
    if (!saving) setDraft(change)
  }

  const isNew = !start.uid
  useEffect(() => {
    if (!autoFocus) return
    const idle = autoFocus === 'idle'
    if (idle && document.activeElement !== document.body) return
    if (isNew && typeRef.current) focusType(typeRef.current, { preventScroll: idle })
    else dateRef.current?.focus({ preventScroll: idle })
  }, [autoFocus, isNew])

  const dirty = isChanged(draft, start)
  useUnsaved(dirty)
  useEffect(() => {
    onDirty?.(dirty)
    return () => onDirty?.(false)
  }, [dirty, onDirty])

  function pickPayee(p: PayeeItem) {
    if (saving) return
    pickedName.current = p.name ?? ''
    setDraft((d) => ({ ...d, payeeUid: p.uid, payeeName: p.name ?? '', payeeText: p.name ?? '' }))
    if (!p.uid || !canFill(draft)) return
    const ticket = ++pending.current
    readLast(p.uid, ctx.accountUid).then(
      (last) => {
        if (ticket !== pending.current) return
        // Only if nothing has been typed in the meantime.
        setDraft((d) => (d.payeeUid === p.uid && canFill(d) ? fillFrom(d, last, ctx) : d))
      },
      // A fill that cannot be read is no reason to stop entry: the fields stay as typed.
      () => {},
    )
  }

  /** Typing away from the payee picked forgets it, and any fill from it still on its way. */
  function changePayee(payeeText: string) {
    if (saving) return
    if (pickedName.current !== undefined && payeeText !== pickedName.current) {
      pickedName.current = undefined
      pending.current += 1
      setDraft((d) => ({ ...d, payeeText, payeeUid: undefined, payeeName: undefined }))
    } else {
      setDraft((d) => ({ ...d, payeeText }))
    }
  }

  function submit(e: FormEvent) {
    e.preventDefault()
    if (save.isPending) return
    // Nothing to save: the transaction stays as it is.
    if (recur && start.uid && !dirty) {
      recur(start.uid)
      return
    }
    let request
    try {
      request = toSave(draft, ctx)
    } catch (err) {
      setError(err)
      return
    }
    send(request)
  }

  function send(request: Save) {
    setError(undefined)
    save.mutate(request, {
      onSuccess: (saved) => (recur ? recur(saved.uid ?? '') : onSaved(saved, draft)),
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

  const title = draft.uid ? t('register.entry.editTitle') : t('register.entry.newTitle')

  return (
    <Paper withBorder p="xs">
      <form aria-label={title} onSubmit={submit} onKeyDown={onKeyDown}>
        <Stack gap={6}>
          <EntryHead
            title={title}
            draft={draft}
            ctx={ctx}
            typeRef={typeRef}
            options={options}
            onType={
              saving ? undefined : (type) => update((d) => ({ ...d, type, typePicked: true }))
            }
          />
          <EntryFields
            draft={draft}
            ctx={ctx}
            dateRef={dateRef}
            classifications={classificationList}
            changes={{
              accounts,
              saving,
              update,
              onPayeeText: changePayee,
              onPickPayee: pickPayee,
              onSplit: () => {
                if (!saving) setSplitOpen(true)
              },
            }}
          />
          <ClassificationsFailed query={classifications} />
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
          <Group justify="space-between" className={classes.foot}>
            <Group gap="md">
              <ClearedBox
                state={draft.clearedState}
                onChange={(clearedState) => update((d) => ({ ...d, clearedState }))}
              />
              {onRecur && (
                <Checkbox
                  label={t('register.entry.recur')}
                  checked={recurring}
                  onChange={(e) => {
                    if (!saving) setRecurring(e.currentTarget.checked)
                  }}
                />
              )}
              <Text size="xs" c="dimmed">
                {t('register.entry.hint')}
              </Text>
            </Group>
            <Group gap="xs" justify="flex-end">
              {save.isPending && <Loader size="xs" aria-label={t('register.entry.saving')} />}
              {isNew && draft.type && (
                <CommonMenu
                  type={draft.type}
                  ctx={ctx}
                  accounts={accounts}
                  disabled={saving}
                  onTransferTo={(uid) => update((d) => pickAccount(d, 'to', uid, live))}
                />
              )}
              {draft.type !== 'transfer' && (
                <Button variant="default" disabled={saving} onClick={() => setSplitOpen(true)}>
                  {t('register.entry.split')}
                </Button>
              )}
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
          </Group>
        </Stack>
      </form>
      {/* Outside the form, so that keys in the editor do not reach the form's Enter and Esc. */}
      <SplitEditor
        opened={splitOpen}
        amount={draft.amount}
        lines={draft.lines}
        currency={draft.currency}
        ctx={live}
        accounts={accounts}
        kinds={kindsOf(draft.type)}
        classifications={classificationList}
        inherited={draft.classified}
        onClose={() => setSplitOpen(false)}
        onDone={({ amount, currency, lines }) => {
          setDraft((d) =>
            asTransfer(
              {
                ...d,
                amount,
                currency,
                lines: lines.length === 1 ? [{ ...lines[0], amount }] : lines,
              },
              live,
            ),
          )
          setSplitOpen(false)
        }}
      />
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

export interface EditEntryProps extends Omit<EntryFormProps, 'initial' | 'onDelete' | 'onReload'> {
  uid: string
  /** Asks to delete the transaction, at the version the editor read. */
  onDelete?: (version: number) => void
}

/** The entry row editing an existing transaction: reads it, then shows it in the form. */
export function EditEntry({ uid, ctx, onCancel, onDelete, ...rest }: EditEntryProps) {
  const { t } = useTranslation()
  const txn = useTxn(uid)
  const refresh = useRefresh()
  // The draft is made once, when the transaction arrives; later reads do not reset the typing.
  // A reload, asked for after a stale save, drops it and reads again: the form starts afresh.
  const [initial, setInitial] = useState<Draft>()
  const [reloading, setReloading] = useState(false)
  if (txn.data && !txn.isError && !initial && !reloading) {
    setInitial(draftFromTxn(txn.data, ctx))
  }

  async function reload() {
    setReloading(true)
    setInitial(undefined)
    refresh()
    await txn.refetch()
    setReloading(false)
  }

  if (initial) {
    const version = initial.version
    return (
      <EntryForm
        initial={initial}
        ctx={ctx}
        onCancel={onCancel}
        onDelete={onDelete && version !== undefined ? () => onDelete(version) : undefined}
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

export interface ViewEntryProps {
  row: RegisterRow
  ctx: RegisterContext
  /** Starts a new transaction, where one can be entered. */
  onNew?: () => void
  /** Edits the transaction, with its split editor open when asked. */
  onEdit: (split: boolean) => void
  options?: ReactNode
}

/** The entry row showing the transaction selected in the register, read only. */
export function ViewEntry({ row, ctx, onNew, onEdit, options }: ViewEntryProps) {
  const { t } = useTranslation()
  const classifications = useClassifications()
  const classificationList = classifications.data ?? []
  // The row has no classification values: they are read where the book has any to show.
  const txn = useShownTxn(row.uid ?? '', row.version, classificationList.length > 0)
  const draft = useMemo(() => {
    const shown = draftFromRow(row, ctx)
    if (!txn.data) return shown
    const { classifications: own, splits } = txn.data
    const [line] = splits?.length === 1 ? splits : []
    const classified = overlaid(
      classifiedFrom(own, ctx.pathSeparator),
      classifiedFrom(line?.classifications, ctx.pathSeparator),
    )
    return { ...shown, classified }
  }, [row, ctx, txn.data])
  const title = t('register.entry.viewTitle')
  return (
    <Paper withBorder p="xs">
      <form aria-label={title} onSubmit={(e) => e.preventDefault()}>
        <Stack gap={6}>
          <EntryHead
            title={title}
            draft={draft}
            ctx={ctx}
            onNew={onNew}
            onEdit={() => onEdit(false)}
            options={options}
          />
          <EntryFields draft={draft} ctx={ctx} classifications={classificationList} />
          <ClassificationsFailed query={classifications} />
          {txn.isError && <Alert color="red">{errorText(t, txn.error)}</Alert>}
          <Group justify="space-between" className={classes.foot}>
            <Group gap="md">
              <ClearedBox state={draft.clearedState} />
              <Text size="xs" c="dimmed">
                {t('register.entry.viewHint')}
              </Text>
            </Group>
            {draft.type !== 'transfer' && (
              <Button variant="default" onClick={() => onEdit(true)}>
                {t('register.entry.split')}
              </Button>
            )}
          </Group>
        </Stack>
      </form>
    </Paper>
  )
}

/** Whether a transaction is cleared; a reconciled one is left to reconciling. */
function ClearedBox({
  state,
  onChange,
}: {
  state: Draft['clearedState']
  onChange?: (state: Draft['clearedState']) => void
}) {
  const { t } = useTranslation()
  return (
    <Checkbox
      label={t(
        state === 'reconciled' ? 'register.state.reconciled.name' : 'register.state.cleared.name',
      )}
      checked={state !== 'uncleared'}
      disabled={!onChange || state === 'reconciled'}
      onChange={(e) => onChange?.(e.currentTarget.checked ? 'cleared' : 'uncleared')}
    />
  )
}
