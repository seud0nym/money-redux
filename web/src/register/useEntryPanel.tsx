import { Alert, Button, Group, Modal, Stack, Text } from '@mantine/core'
import { useEffect, useMemo, useRef, useState } from 'react'
import type { ReactNode, RefObject } from 'react'
import { useTranslation } from 'react-i18next'
import { useAccount, useAccounts } from '../accounts/useAccounts'
import { errorText } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import { today } from '../lib/date'
import { useFormatLocale } from '../settings/FormatSettings'
import { emptyDraft } from './draft'
import type { EntryContext } from './draft'
import { EditEntry, EntryForm } from './EntryForm'
import { ReconciledQuestion, reconciledChange } from './reconciled'
import type { ReconciledChange } from './reconciled'
import { isStale, useDeleteTxn, useRefresh } from './useEntry'
import type { Deletion } from './useEntry'
import type { RegisterRow } from './useRegister'

/** The entry row and delete question of an account's transaction list. */
export interface EntryPanel {
  /** Opens a row in the entry form. */
  edit: (row: RegisterRow) => void
  /** Asks to delete a row. */
  remove: (row: RegisterRow) => void
  /** The entry row (with its failure notice) and the delete dialog. */
  element: ReactNode
  /** What the entry form knows of the account; undefined until it is read. */
  ctx: EntryContext | undefined
}

/**
 * The entry row under an account's list of transactions: a new transaction, or the row being
 * edited. `gridRef` is the list, which takes focus back when an edit ends.
 *
 * @param startDate the date a new entry starts on until one is saved; today by default
 */
export function useEntryPanel(
  uid: string,
  gridRef: RefObject<HTMLDivElement | null>,
  startDate?: string,
): EntryPanel {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const account = useAccount(uid)
  const units = useMinorUnits()
  const minorUnits = units.data

  const accounts = useAccounts()
  const [editing, setEditing] = useState<RegisterRow>()
  // The uid being edited now: a delete that finishes late must not close another row's editor.
  const editingUid = useRef<string | undefined>(undefined)
  useEffect(() => {
    editingUid.current = editing?.uid
  }, [editing])
  // The transaction to delete, and whether the editor asked (else the grid did).
  const [deleting, setDeleting] = useState<Deletion & { fromEditor: boolean }>()
  // What the delete does to reconciled transactions, once the server has asked.
  const [reconciled, setReconciled] = useState<ReconciledChange>()
  // Counts the editor's reloads after a stale delete, so it reads the transaction afresh.
  const [reloads, setReloads] = useState(0)
  // A new entry starts on the date of the last one saved, for runs of entries from one statement.
  const [entryDate, setEntryDate] = useState(() => startDate ?? today())
  // Counts the new entries started, so each starts afresh.
  const [entries, setEntries] = useState(0)
  // Whether a new entry row takes focus: after a new entry is saved or cancelled, not after an
  // edit ends, which gives focus back to the grid.
  const [focusEntry, setFocusEntry] = useState(false)
  const remove = useDeleteTxn()
  const refresh = useRefresh()

  const accountList = useMemo(() => accounts.data?.accounts ?? [], [accounts.data])
  const currency = account.data?.currency
  // The entry row waits for the account list too: a transfer's label and other currency come
  // from it, and an editor's draft is made once.
  // Loaded once is enough: a later refresh that fails keeps the list, and the row being typed.
  const accountsLoaded = accounts.data !== undefined
  const ctx = useMemo<EntryContext | undefined>(() => {
    if (!currency || !accountsLoaded || !minorUnits) return undefined
    const names = new Map(accountList.map((a) => [a.uid, a]))
    return {
      accountUid: uid,
      currency,
      locale,
      minorUnits,
      currencyOf: (other) => names.get(other)?.currency,
      transferLabel: (other) =>
        t('register.entry.transferOption', { account: names.get(other)?.name ?? '' }),
      pathSeparator: t('register.pathSeparator'),
    }
  }, [uid, currency, accountsLoaded, minorUnits, locale, accountList, t])

  /** Back to a new entry, with focus back in the grid when an edit ends. */
  function endEdit() {
    setEditing(undefined)
    setEntries((n) => n + 1)
    setFocusEntry(false)
    gridRef.current?.focus()
  }

  function confirmDelete() {
    if (!deleting) return
    remove.mutate(
      {
        uid: deleting.uid,
        version: deleting.version,
        confirmReconciled: reconciled?.confirm,
      },
      {
        onError: (err) => setReconciled(reconciledChange(err)),
        onSuccess: () => {
          if (editingUid.current === deleting.uid) endEdit()
          setDeleting(undefined)
          gridRef.current?.focus()
        },
      },
    )
  }

  /** Asks to delete a transaction at the version read: the register row's, or the editor's. */
  function askDelete(uid: string | undefined, version: number, fromEditor: boolean) {
    if (!uid) return
    remove.reset()
    setReconciled(undefined)
    setDeleting({ uid, version, fromEditor })
  }

  /**
   * After a delete refused because the transaction changed elsewhere: reads the register again,
   * and, when the editor asked, the transaction too, so the change can be seen. The editor then
   * starts afresh from the new read. A delete asked from the grid leaves an open editor's typing
   * alone: its own save is refused if it is stale, and offers its own reload.
   */
  function reloadStale() {
    if (deleting?.fromEditor) {
      refresh(deleting.uid)
      setReloads((n) => n + 1)
    } else {
      refresh()
    }
    setDeleting(undefined)
    gridRef.current?.focus()
  }

  const element = (
    <>
      {accounts.isError && !accountsLoaded && (
        <Alert color="red">
          <Group justify="space-between">
            <Text size="sm">{t('register.entry.accountsFailed')}</Text>
            <Button size="xs" variant="default" onClick={() => void accounts.refetch()}>
              {t('register.retry')}
            </Button>
          </Group>
        </Alert>
      )}
      {ctx &&
        (editing?.uid ? (
          <EditEntry
            key={`edit-${editing.uid}-${reloads}`}
            uid={editing.uid}
            ctx={ctx}
            accounts={accountList}
            autoFocus
            onSaved={endEdit}
            onCancel={endEdit}
            onDelete={(version) => askDelete(editing.uid, version, true)}
          />
        ) : (
          <EntryForm
            key={`new-${entries}`}
            initial={emptyDraft(entryDate, ctx.currency)}
            ctx={ctx}
            accounts={accountList}
            autoFocus={focusEntry}
            onSaved={(_, draft) => {
              setEntryDate(draft.postedOn)
              setEntries((n) => n + 1)
              setFocusEntry(true)
            }}
            onCancel={() => {
              setEntries((n) => n + 1)
              setFocusEntry(true)
            }}
          />
        ))}
      <Modal
        opened={deleting !== undefined}
        onClose={() => setDeleting(undefined)}
        title={t('register.entry.deleteTitle')}
        closeButtonProps={{ 'aria-label': t('register.entry.close') }}
      >
        <Stack>
          {reconciled ? (
            <ReconciledQuestion change={reconciled} accounts={accountList} />
          ) : (
            <Text size="sm">{t('register.entry.deleteConfirm')}</Text>
          )}
          {remove.isError && !reconciled && <Alert color="red">{errorText(t, remove.error)}</Alert>}
          <Group justify="end">
            {/* The question takes focus from Delete, so that a second Enter does not answer it. */}
            <Button
              key={reconciled?.confirm ?? 'first'}
              variant="default"
              autoFocus={reconciled !== undefined}
              onClick={() => setDeleting(undefined)}
            >
              {t('register.entry.cancel')}
            </Button>
            {isStale(remove.error) ? (
              <Button onClick={reloadStale} data-autofocus>
                {t('register.entry.reload')}
              </Button>
            ) : (
              <Button color="red" loading={remove.isPending} onClick={confirmDelete} data-autofocus>
                {reconciled ? t('register.entry.reconciled.delete') : t('register.entry.delete')}
              </Button>
            )}
          </Group>
        </Stack>
      </Modal>
    </>
  )

  return {
    edit: setEditing,
    remove: (row) => askDelete(row.uid, row.version, false),
    element,
    ctx,
  }
}
