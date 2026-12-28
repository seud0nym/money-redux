import { Alert, Button, Group, Modal, Stack, Text } from '@mantine/core'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import type { ReactNode, RefObject } from 'react'
import { useTranslation } from 'react-i18next'
import { useNavigate } from 'react-router-dom'
import { useAccount, useAccounts } from '../accounts/useAccounts'
import { errorText } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import { useAskUnsaved } from '../app/useAskUnsaved'
import { today } from '../lib/date'
import { useFormatLocale } from '../settings/FormatSettings'
import { emptyDraft } from './draft'
import type { RegisterContext } from './draft'
import { EditEntry, EntryForm, ViewEntry } from './EntryForm'
import { typeNames } from './entryTypes'
import { ReconciledQuestion, reconciledChange } from './reconciled'
import type { ReconciledChange } from './reconciled'
import { atTransaction } from './place'
import { TxnMenu } from './TxnMenu'
import type { Box } from './TxnMenu'
import { isStale, useDeleteTxn, useRefresh } from './useEntry'
import type { Deletion } from './useEntry'
import { useMarkAs } from './useMarkAs'
import type { RegisterRow } from './useRegister'

/** The entry row and delete question of an account's transaction list. */
export interface EntryPanel {
  /**
   * Shows a row in the entry form, read only, asking first if that would lose what is typed there.
   * A row selected `quietly` is not shown then, and nothing is asked.
   */
  select: (row: RegisterRow, quietly?: boolean) => void
  /** Opens a row in the entry form to edit it, asking first in the same way. */
  edit: (row: RegisterRow) => void
  /** Asks to delete a row. */
  remove: (row: RegisterRow) => void
  /** Opens a row's menu beside a box in the window. */
  openMenu: (row: RegisterRow, at: Box) => void
  /** The entry row (with its failure notice), the menu and the dialogs. */
  element: ReactNode
  /** What the entry form knows of the account; undefined until it is read. */
  ctx: RegisterContext | undefined
}

/** A row to open in the form: to edit, when asked with its split editor open, or else to show. */
interface Opening {
  row: RegisterRow
  edit?: { split: boolean }
}

/**
 * The entry row under an account's list of transactions: a new transaction, the row selected, or
 * the row being edited. `gridRef` is the list, which takes focus back when an edit ends, and `rows`
 * what is in it.
 *
 * @param startDate the date a new entry starts on until one is saved; today by default
 * @param newEntries whether a new transaction can be entered; if not, only the rows can be shown,
 *     edited and deleted
 * @param onTyped told, as a stable function, whether something not yet saved is typed
 * @param focus whether the new entry takes the focus when the page opens, if nothing has it
 * @param show the uid of a row to show first, if it is in the list once that is read
 * @param onFind for a page with a menu for each row: goes to the page's filter
 */
export function useEntryPanel(
  uid: string,
  gridRef: RefObject<HTMLDivElement | null>,
  rows: RegisterRow[],
  {
    startDate,
    focus = false,
    newEntries = true,
    onTyped,
    show,
    onFind,
  }: {
    startDate?: string
    focus?: boolean
    newEntries?: boolean
    onTyped?: (typed: boolean) => void
    show?: string
    onFind?: () => void
  } = {},
): EntryPanel {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const account = useAccount(uid)
  const units = useMinorUnits()
  const minorUnits = units.data

  const accounts = useAccounts()
  const [editing, setEditing] = useState<{ uid: string; split: boolean }>()
  // The row shown while nothing is edited; once it is not in the list, a new entry is. It is then
  // forgotten: were it shown again when it came back, what had been typed would go.
  const [selected, setSelected] = useState<string>()
  const shown = selected === undefined ? undefined : rows.find((r) => r.uid === selected)
  if (selected !== undefined && !shown && !editing) setSelected(undefined)
  const [awaited, setAwaited] = useState(show)
  if (awaited !== undefined && rows.length > 0) {
    setAwaited(undefined)
    if (rows.some((r) => r.uid === awaited)) setSelected(awaited)
  }
  // Whether something is typed in the form, the row to open instead once the user has agreed to
  // lose it, and the field to go back to if not.
  const dirty = useRef(false)
  const onDirty = useCallback(
    (typed: boolean) => {
      dirty.current = typed
      // Showing the row waited for would lose it.
      if (typed) setAwaited(undefined)
      onTyped?.(typed)
    },
    [onTyped],
  )
  const [leaving, setLeaving] = useState<Opening>()
  const lastField = useRef<HTMLElement>(undefined)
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
  // Whether a new entry row takes focus: when asked for, and after another is saved or cancelled,
  // but not when it is there because the row shown has gone.
  const [focusEntry, setFocusEntry] = useState<boolean | 'idle'>(focus && 'idle')
  const remove = useDeleteTxn()
  const refresh = useRefresh()

  const accountList = useMemo(() => accounts.data?.accounts ?? [], [accounts.data])
  const currency = account.data?.currency
  const kind = account.data?.kind
  // The entry row waits for the account list too: a transfer's label and other currency come
  // from it, and an editor's draft is made once.
  // Loaded once is enough: a later refresh that fails keeps the list, and the row being typed.
  const accountsLoaded = accounts.data !== undefined
  const ctx = useMemo<RegisterContext | undefined>(() => {
    if (!currency || !kind || !accountsLoaded || !minorUnits) return undefined
    const names = new Map(accountList.map((a) => [a.uid, a]))
    return {
      accountUid: uid,
      currency,
      kind,
      locale,
      minorUnits,
      currencyOf: (other) => names.get(other)?.currency,
      accountName: (other) => names.get(other)?.name ?? '',
      transferLabel: (other) =>
        t('register.entry.transferOption', { account: names.get(other)?.name ?? '' }),
      pathSeparator: t('register.pathSeparator'),
    }
  }, [uid, currency, kind, accountsLoaded, minorUnits, locale, accountList, t])

  // The row whose menu is open, or was last, where, and what gets the focus back from it.
  const [menu, setMenu] = useState<{ uid?: string; at: Box; from: HTMLElement | null }>()
  const [menuOpened, setMenuOpened] = useState(false)
  // Whether the menu was open as Options was pressed, which has closed it before the click.
  const optionsPressed = useRef(false)
  const menuRow = menu && rows.find((r) => r.uid === menu.uid)
  const navigate = useNavigate()
  const [askUnsaved, unsavedQuestion] = useAskUnsaved(() => lastField.current?.focus())
  const [markAs, canMark, markDialogs] = useMarkAs(ctx, accountList, (marked) => {
    // An editor open on it would be refused as stale. One with something typed is left to say so.
    if (editingUid.current !== marked || dirty.current) return
    refresh(marked)
    setReloads((n) => n + 1)
  })

  function openMenu(row: RegisterRow, at: Box, from: HTMLElement | null) {
    setMenu({ uid: row.uid, at, from })
    setMenuOpened(true)
  }

  function open({ row, edit }: Opening) {
    setSelected(row.uid)
    setEditing(edit && row.uid ? { uid: row.uid, split: edit.split } : undefined)
    setFocusEntry(false)
  }

  /** Opens a row, unless it is being edited already; asks first if something typed would go. */
  function openAsking(opening: Opening) {
    if (editing && opening.row.uid === editing.uid) return
    if (dirty.current) setLeaving(opening)
    else open(opening)
  }

  const editRow = (row: RegisterRow) => openAsking({ row, edit: { split: false } })
  const removeRow = (row: RegisterRow) => askDelete(row.uid, row.version, false)

  function keepTyping() {
    setLeaving(undefined)
    lastField.current?.focus()
  }

  function discard() {
    if (leaving) open(leaving)
    setLeaving(undefined)
    if (!leaving?.edit) gridRef.current?.focus()
  }

  /** A fresh new entry, with the focus. */
  function startNew() {
    setSelected(undefined)
    setEntries((n) => n + 1)
    setFocusEntry(true)
  }

  /** Back to showing the row, with the focus in the grid. */
  function endEdit() {
    setEditing(undefined)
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
          setSelected((s) => (s === deleting.uid ? undefined : s))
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

  const options = onFind && (
    <Button
      size="xs"
      variant="default"
      disabled={!shown || editing !== undefined}
      aria-haspopup="menu"
      aria-expanded={menuOpened}
      onPointerDown={() => {
        optionsPressed.current = menuOpened
      }}
      onClick={(e) => {
        const closed = optionsPressed.current
        optionsPressed.current = false
        if (shown && !closed) {
          openMenu(shown, e.currentTarget.getBoundingClientRect(), e.currentTarget)
        }
      }}
    >
      {t('register.menu.options')}
    </Button>
  )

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
      {ctx && (
        <div
          onFocus={(e) => {
            lastField.current = e.target
          }}
        >
          {editing ? (
            <EditEntry
              key={`edit-${editing.uid}-${reloads}`}
              uid={editing.uid}
              ctx={ctx}
              accounts={accountList}
              autoFocus
              startSplit={editing.split}
              options={options}
              onDirty={onDirty}
              onSaved={endEdit}
              onCancel={endEdit}
              onDelete={(version) => askDelete(editing.uid, version, true)}
            />
          ) : shown ? (
            <ViewEntry
              row={shown}
              ctx={ctx}
              onNew={newEntries ? startNew : undefined}
              onEdit={(split) => open({ row: shown, edit: { split } })}
              options={options}
            />
          ) : newEntries ? (
            <EntryForm
              key={`new-${entries}`}
              initial={emptyDraft(entryDate, ctx.currency, typeNames(ctx.kind) && 'out')}
              ctx={ctx}
              accounts={accountList}
              autoFocus={focusEntry}
              options={options}
              onDirty={onDirty}
              onSaved={(_, draft) => {
                setEntryDate(draft.postedOn)
                startNew()
              }}
              onCancel={startNew}
            />
          ) : null}
        </div>
      )}
      {onFind && (
        <TxnMenu
          row={menuRow}
          at={menu?.at}
          opened={menuOpened}
          onClose={() => setMenuOpened(false)}
          focusBack={() => menu?.from?.focus({ preventScroll: true })}
          onEdit={editRow}
          onDelete={removeRow}
          onGoTo={(accountUid, txnUid) =>
            askUnsaved(() => void navigate(atTransaction(accountUid, txnUid)))
          }
          onMark={markAs}
          canMark={canMark}
          onFind={onFind}
        />
      )}
      {markDialogs}
      {unsavedQuestion}
      {/* The second click of a double click is not an answer. */}
      <Modal
        opened={leaving !== undefined}
        onClose={keepTyping}
        closeOnClickOutside={false}
        returnFocus={false}
        title={t('register.entry.leave.title')}
        closeButtonProps={{ 'aria-label': t('register.entry.close') }}
      >
        <Stack>
          <Text size="sm">{t('register.entry.leave.body')}</Text>
          <Group justify="end">
            <Button variant="default" onClick={discard}>
              {t('register.entry.leave.discard')}
            </Button>
            <Button onClick={keepTyping} data-autofocus>
              {t('register.entry.leave.keep')}
            </Button>
          </Group>
        </Stack>
      </Modal>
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
    select: (row, quietly) => {
      if (!quietly || !dirty.current) openAsking({ row })
    },
    edit: editRow,
    remove: removeRow,
    openMenu: (row, at) => openMenu(row, at, gridRef.current),
    element,
    ctx,
  }
}
