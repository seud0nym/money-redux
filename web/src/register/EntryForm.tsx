import { Alert, Button, Group, Loader, Paper, Stack, Text, TextInput, Title } from '@mantine/core'
import { useEffect, useRef, useState } from 'react'
import type { FormEvent, KeyboardEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { canFill, draftFromTxn, fillFrom, NO_TARGET, needsOtherAmount, toSave } from './draft'
import type { Draft, EntryContext, LineDraft, Target } from './draft'
import classes from './Entry.module.css'
import { PayeePicker, TargetPicker } from './pickers'
import type { AccountSummary } from './pickers'
import { SplitEditor } from './SplitEditor'
import { isStale, readLast, useRefresh, useSaveTxn, useTxn } from './useEntry'
import type { PayeeItem, TxnDetail } from './useEntry'

export interface EntryFormProps {
  initial: Draft
  ctx: EntryContext
  accounts: AccountSummary[]
  /** Called after a save, with what was saved and the draft it came from. */
  onSaved: (saved: TxnDetail, draft: Draft) => void
  /** Esc or Cancel. */
  onCancel: () => void
  /** Shown when editing: asks to delete the transaction. */
  onDelete?: () => void
  /**
   * When editing: reads the transaction again, discarding what was typed. Offered when a save is
   * refused because the transaction changed elsewhere after it was read.
   */
  onReload?: () => void
  /** Focus the first field when shown. */
  autoFocus?: boolean
}

/**
 * The entry row under the register: a new transaction, or the one being edited. Tab moves through
 * the fields, Enter saves and Esc cancels. Picking a payee for a new transaction fills in the
 * category (or split, or transfer) and amount of its last transaction in this account.
 */
export function EntryForm({
  initial,
  ctx,
  accounts,
  onSaved,
  onCancel,
  onDelete,
  onReload,
  autoFocus,
}: EntryFormProps) {
  const { t } = useTranslation()
  const [draft, setDraft] = useState(initial)
  const [error, setError] = useState<unknown>()
  const [splitOpen, setSplitOpen] = useState(false)
  const save = useSaveTxn(ctx.accountUid)
  const dateRef = useRef<HTMLInputElement>(null)
  // Counts payee picks and changes, so that a payee's last transaction that arrives after
  // another pick or a different name is dropped.
  const pending = useRef(0)
  // The draft as last rendered, for answers that arrive after more typing.
  const latest = useRef(draft)
  useEffect(() => {
    latest.current = draft
  }, [draft])
  const pickedName = useRef(initial.payeeUid ? initial.payeeName : undefined)

  useEffect(() => {
    if (autoFocus) dateRef.current?.focus()
  }, [autoFocus])

  const split = draft.lines.length > 1
  const line = draft.lines[0]
  const other = split ? undefined : needsOtherAmount(line, ctx)

  function setLine(change: (l: LineDraft) => LineDraft) {
    setDraft((d) => ({ ...d, lines: [change(d.lines[0]), ...d.lines.slice(1)] }))
  }

  function pickPayee(p: PayeeItem) {
    pickedName.current = p.name ?? ''
    setDraft((d) => ({ ...d, payeeUid: p.uid, payeeName: p.name ?? '', payeeText: p.name ?? '' }))
    if (!p.uid || !canFill(draft)) return
    const ticket = ++pending.current
    readLast(p.uid, ctx.accountUid).then(
      (last) => {
        if (!last || ticket !== pending.current) return
        // Only if nothing has been typed in the meantime.
        setDraft((d) => (d.payeeUid === p.uid && canFill(d) ? fillFrom(d, last, ctx) : d))
      },
      // No last transaction to copy is no reason to stop entry: the fields stay as typed.
      () => {},
    )
  }

  /** Typing away from the payee picked forgets it, and any fill from it still on its way. */
  function changePayee(payeeText: string) {
    if (pickedName.current !== undefined && payeeText !== pickedName.current) {
      pickedName.current = undefined
      pending.current += 1
      setDraft((d) => ({ ...d, payeeText, payeeUid: undefined, payeeName: undefined }))
    } else {
      setDraft((d) => ({ ...d, payeeText }))
    }
  }

  /**
   * A payee created by a save is kept, so a save retried after an error does not make another; but
   * only while the payee field still reads the name sent, so that a correction typed meanwhile wins.
   */
  function payeeCreated(p: PayeeItem) {
    const d = latest.current
    if (d.payeeUid || d.payeeText.trim() !== (p.name ?? '')) return
    pickedName.current = p.name ?? ''
    setDraft((x) => ({ ...x, payeeUid: p.uid, payeeName: p.name ?? '', payeeText: p.name ?? '' }))
  }

  function submit(e: FormEvent) {
    e.preventDefault()
    if (save.isPending) return
    let request
    try {
      request = toSave(draft, ctx)
    } catch (err) {
      setError(err)
      return
    }
    setError(undefined)
    save.mutate(
      { ...request, onPayeeCreated: payeeCreated },
      {
        onSuccess: (saved) => onSaved(saved, draft),
        onError: setError,
      },
    )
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
        <Stack gap="xs">
          <Title order={2} size="h5">
            {title}
          </Title>
          <div className={classes.entry}>
            <TextInput
              ref={dateRef}
              type="date"
              label={t('register.entry.date')}
              value={draft.postedOn}
              onChange={(e) => {
                const postedOn = e.currentTarget.value
                setDraft((d) => ({ ...d, postedOn }))
              }}
            />
            <TextInput
              label={t('register.entry.number')}
              value={draft.number}
              onChange={(e) => {
                const number = e.currentTarget.value
                setDraft((d) => ({ ...d, number }))
              }}
            />
            <PayeePicker
              label={t('register.entry.payee')}
              text={draft.payeeText}
              pickedName={draft.payeeUid ? draft.payeeName : undefined}
              onText={changePayee}
              onPick={pickPayee}
            />
            {split ? (
              <TextInput
                label={t('register.entry.category')}
                value={t('register.entry.splitSummary', { count: draft.lines.length })}
                readOnly
                onClick={() => setSplitOpen(true)}
              />
            ) : (
              <TargetPicker
                label={t('register.entry.category')}
                text={line.targetText}
                target={line.target}
                ctx={ctx}
                accounts={accounts}
                onText={(text) =>
                  setLine((l) => ({
                    ...l,
                    targetText: text,
                    target:
                      l.target.kind !== 'none' && text === l.target.label ? l.target : NO_TARGET,
                  }))
                }
                onPick={(target: Target) =>
                  setLine((l) => ({
                    ...l,
                    target,
                    targetText: target.kind === 'none' ? '' : target.label,
                  }))
                }
              />
            )}
            <TextInput
              label={t('register.entry.memo')}
              value={draft.memo}
              onChange={(e) => {
                const memo = e.currentTarget.value
                setDraft((d) => ({ ...d, memo }))
              }}
            />
            <TextInput
              className={classes.amount}
              label={t('register.entry.amount')}
              value={draft.amount}
              inputMode="decimal"
              onChange={(e) => {
                const amount = e.currentTarget.value
                setDraft((d) => ({ ...d, amount }))
              }}
            />
          </div>
          {other && (
            <Group justify="end">
              <TextInput
                className={classes.amount}
                label={t('register.entry.otherAmount', { currency: other })}
                value={line.otherAmount}
                inputMode="decimal"
                onChange={(e) => {
                  const otherAmount = e.currentTarget.value
                  setLine((l) => ({ ...l, otherAmount }))
                }}
              />
            </Group>
          )}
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
          <Group justify="space-between">
            <Text size="xs" c="dimmed">
              {t('register.entry.hint')}
            </Text>
            <Group gap="xs">
              {save.isPending && <Loader size="xs" aria-label={t('register.entry.saving')} />}
              <Button variant="default" onClick={() => setSplitOpen(true)}>
                {t('register.entry.split')}
              </Button>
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
        ctx={ctx}
        accounts={accounts}
        onClose={() => setSplitOpen(false)}
        onDone={(amount, lines) => {
          setDraft((d) => ({
            ...d,
            amount,
            lines: lines.length === 1 ? [{ ...lines[0], amount }] : lines,
          }))
          setSplitOpen(false)
        }}
      />
    </Paper>
  )
}

export interface EditEntryProps extends Omit<EntryFormProps, 'initial' | 'onDelete' | 'onReload'> {
  uid: string
  /** The register row edited: its payee's name labels the payee field. */
  row: { payeeUid?: string | null; payeeName?: string | null }
  /** Asks to delete the transaction, at the version the editor read. */
  onDelete?: (version: number) => void
}

/** The entry row editing an existing transaction: reads it, then shows it in the form. */
export function EditEntry({ uid, row, ctx, onCancel, onDelete, ...rest }: EditEntryProps) {
  const { t } = useTranslation()
  const txn = useTxn(uid)
  const refresh = useRefresh()
  // The draft is made once, when the transaction arrives; later reads do not reset the typing.
  // A reload, asked for after a stale save, drops it and reads again: the form starts afresh.
  const [initial, setInitial] = useState<Draft>()
  const [reloading, setReloading] = useState(false)
  if (txn.data && !txn.isError && !initial && !reloading) {
    setInitial(draftFromTxn(txn.data, row, ctx))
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
