import { Alert, Button, Group, Modal, Select, Stack, Text } from '@mantine/core'
import { useState } from 'react'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { newUid } from '../lib/uid'
import type { EntryContext } from './draft'
import { copyInput } from './mark'
import type { AccountSummary } from './pickers'
import { reconciledChange, ReconciledQuestion } from './reconciled'
import type { ReconciledChange } from './reconciled'
import { isStale, isUidInUse, useCopyTxn, useMoveTxn, useRefresh, useTxn } from './useEntry'
import type { TxnDetail } from './useEntry'
import type { RegisterRow } from './useRegister'

export type MoveOrCopy = 'move' | 'copy'

/** Whether an account's transactions can be moved out of it, or into it: the server's rule. */
export function takesMoves(a: AccountSummary | undefined): boolean {
  return a !== undefined && a.kind !== 'investment' && !a.valueOnly
}

/**
 * The accounts that can take the transaction: open, in the same currency, one that takes moves,
 * other than the one it is in and the ones at the other side of its transfers.
 */
function offered(accounts: AccountSummary[], ctx: EntryContext, txn: TxnDetail) {
  const others = new Set((txn.splits ?? []).map((s) => s.transferAccountUid))
  return accounts.filter(
    (a) =>
      a.uid &&
      a.uid !== ctx.accountUid &&
      !others.has(a.uid) &&
      !a.closed &&
      a.currency === ctx.currency &&
      takesMoves(a),
  )
}

/**
 * Cuts and pastes a transaction to another account, or copies it there, asking for the account.
 *
 * @param onDone called once it is done
 * @returns the function that asks, and the dialog to put on the page
 */
export function useMoveCopy(
  ctx: EntryContext | undefined,
  accounts: AccountSummary[],
  onDone: () => void,
): [ask: (row: RegisterRow, action: MoveOrCopy) => void, dialog: ReactNode] {
  const [asked, setAsked] = useState<{ row: RegisterRow; action: MoveOrCopy }>()
  return [
    (row, action) => setAsked({ row, action }),
    ctx && asked && (
      <MoveCopyDialog
        key="move-copy"
        {...asked}
        ctx={ctx}
        accounts={accounts}
        onClose={() => setAsked(undefined)}
        onDone={() => {
          setAsked(undefined)
          onDone()
        }}
      />
    ),
  ]
}

function MoveCopyDialog({
  row,
  action,
  ctx,
  accounts,
  onClose,
  onDone,
}: {
  row: RegisterRow
  action: MoveOrCopy
  ctx: EntryContext
  accounts: AccountSummary[]
  onClose: () => void
  onDone: () => void
}) {
  const { t } = useTranslation()
  const txn = useTxn(row.uid ?? '')
  const move = useMoveTxn()
  const copy = useCopyTxn()
  const refresh = useRefresh()
  const [to, setTo] = useState<string | null>(null)
  // One for the dialog, so that sending the copy again after a lost answer makes nothing new.
  const [copyUid] = useState(newUid)
  const [asking, setAsking] = useState<ReconciledChange>()
  const [error, setError] = useState<unknown>()
  const pending = move.isPending || copy.isPending
  // Never from an earlier read, which an editor open on it can have left cached.
  const read = txn.isFetchedAfterMount && txn.isSuccess ? txn.data : undefined
  // Moved by another window since the row was read: what takes it cannot be told from here.
  const gone = read !== undefined && read.accountUid !== ctx.accountUid
  const detail = gone ? undefined : read
  const choices = detail ? offered(accounts, ctx, detail) : []
  // The account list can change under the dialog: a choice no longer offered is none.
  const chosen = choices.some((a) => a.uid === to) ? to : null
  const failure = gone ? new ApiError('STALE') : (error ?? txn.error)

  function failed(err: unknown) {
    const change = reconciledChange(err)
    setAsking(change)
    if (!change) setError(err)
  }

  function send() {
    if (!detail || !chosen || !row.uid) return
    setError(undefined)
    if (action === 'move') {
      move.mutate(
        {
          uid: row.uid,
          version: row.version,
          accountUid: chosen,
          confirmReconciled: asking?.confirm,
        },
        { onSuccess: onDone, onError: failed },
      )
      return
    }
    try {
      copy.mutate(
        { accountUid: chosen, input: copyInput(detail, copyUid, ctx) },
        { onSuccess: onDone, onError: failed },
      )
    } catch (err) {
      setError(err)
    }
  }

  function reload() {
    refresh(row.uid)
    onClose()
  }

  const close = () => {
    if (!pending) onClose()
  }

  return (
    <Modal
      opened
      onClose={close}
      title={t(`register.menu.${action}.title`)}
      closeButtonProps={{ 'aria-label': t('register.entry.close') }}
    >
      <Stack>
        {asking ? (
          <ReconciledQuestion change={asking} accounts={accounts} />
        ) : detail && choices.length === 0 ? (
          <Text size="sm">{t('register.menu.noAccount')}</Text>
        ) : (
          <Select
            label={t('register.menu.account')}
            data={choices.map((a) => ({ value: a.uid ?? '', label: a.name ?? '' }))}
            value={chosen}
            onChange={(uid) => {
              setTo(uid)
              setError(undefined)
            }}
            disabled={!detail || pending}
            searchable
            data-autofocus
          />
        )}
        {failure !== undefined && failure !== null && (
          <Alert color="red">{errorText(t, failure)}</Alert>
        )}
        <Group justify="end">
          {/* The question takes focus, so that a second Enter does not answer it. */}
          <Button
            key={asking?.confirm ?? 'first'}
            variant="default"
            autoFocus={asking !== undefined}
            disabled={pending}
            onClick={onClose}
          >
            {t('register.entry.cancel')}
          </Button>
          {isStale(failure) || isUidInUse(failure) ? (
            <Button onClick={reload}>{t('register.entry.reload')}</Button>
          ) : (
            <Button loading={pending} disabled={!chosen} onClick={send}>
              {asking
                ? t('register.entry.reconciled.change')
                : t(`register.menu.${action}.confirm`)}
            </Button>
          )}
        </Group>
      </Stack>
    </Modal>
  )
}
