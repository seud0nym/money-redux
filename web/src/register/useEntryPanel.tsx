import { Alert, Button, Group, Text } from '@mantine/core'
import { useMemo, useRef, useState } from 'react'
import type { ReactNode, RefObject } from 'react'
import { useTranslation } from 'react-i18next'
import { useLocation, useNavigate } from 'react-router-dom'
import { readFailure } from '../api/errors'
import { useAccount, useAccounts } from '../accounts/useAccounts'
import { FROM_PARAM } from '../bills/place'
import { useMinorUnits } from '../api/useCurrencies'
import { useAskUnsaved } from '../app/useAskUnsaved'
import { today } from '../lib/date'
import { useFormatLocale } from '../settings/FormatSettings'
import { emptyDraft } from './draft'
import type { RegisterContext } from './draft'
import { EditEntry, EntryForm, ViewEntry } from './EntryForm'
import { typeNames } from './entryTypes'
import { atTransaction, TXN_PARAM } from './place'
import { TxnMenu } from './TxnMenu'
import type { Box } from './TxnMenu'
import { useDeleteTxn, useRefresh } from './useEntry'
import { useMarkAs } from './useMarkAs'
import { takesMoves, useMoveCopy } from './useMoveCopy'
import { useRowForm } from './useRowForm'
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
  /** Makes a bill from a row, where one can be. */
  recur: (row: RegisterRow) => void
  /** Opens a row's menu beside a box in the window. */
  openMenu: (row: RegisterRow, at: Box) => void
  /** The entry row (with its failure notice), the menu and the dialogs. */
  element: ReactNode
  /** What the entry form knows of the account; undefined until it is read. */
  ctx: RegisterContext | undefined
}

/**
 * The entry row under an account's list of transactions: a new transaction, the row selected, or
 * the row being edited. `gridRef` is the list, which takes focus back when an edit ends, and `rows`
 * what is in it.
 *
 * @param startDate the date a new entry starts on until one is saved; today by default
 * @param newEntries whether a new transaction can be entered; if not, only the rows can be shown,
 *     edited and deleted
 * @param namedAs the kind of account whose names the types have, if not the account's own
 * @param onTyped told, as a stable function, whether something not yet saved is typed
 * @param focus whether the new entry takes the focus when the page opens, if nothing has it
 * @param show the uid of a row to show first, if it is in the list once that is read
 * @param onFind for a page with a menu for each row: goes to the page's filter. Only such a page
 *     makes bills from its transactions
 */
export function useEntryPanel(
  uid: string,
  gridRef: RefObject<HTMLDivElement | null>,
  rows: RegisterRow[],
  {
    startDate,
    focus = false,
    newEntries = true,
    namedAs,
    onTyped,
    show,
    onFind,
  }: {
    startDate?: string
    focus?: boolean
    newEntries?: boolean
    namedAs?: string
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
  // A new entry starts on the date of the last one saved, for runs of entries from one statement.
  const [entryDate, setEntryDate] = useState(() => startDate ?? today())
  const remove = useDeleteTxn()
  const refresh = useRefresh()

  const accountList = useMemo(() => accounts.data?.accounts ?? [], [accounts.data])
  const form = useRowForm({
    gridRef,
    rows,
    show,
    focus,
    onTyped,
    remove,
    deleteQuestion: t('register.entry.deleteConfirm'),
    refresh,
    accounts: accountList,
  })
  // Whether the editor starts with its split editor open.
  const [startSplit, setStartSplit] = useState(false)
  const currency = account.data?.currency
  const kind = account.data && (namedAs ?? account.data.kind)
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
  const [askUnsaved, unsavedQuestion] = useAskUnsaved(form.focusLast)
  // An editor open on it would be refused as stale. One with something typed is left to say so.
  const [markAs, canMark, markDialogs] = useMarkAs(ctx, accountList, form.reread)
  const [askMoveCopy, moveCopyDialog] = useMoveCopy(ctx, accountList, () =>
    gridRef.current?.focus(),
  )

  const summary = accountList.find((a) => a.uid === uid)
  // A bill is paid from an open account that is not an investment one.
  const billable =
    onFind !== undefined &&
    summary !== undefined &&
    summary.kind !== 'investment' &&
    !summary.closed
  // An opening balance or a valuation belongs to its account.
  const canRecur = (row: RegisterRow) => billable && !row.investment && row.kind === 'standard'
  const pathname = useLocation().pathname

  /** Opens the new bill form filled in from a transaction, to come back to it here. */
  function makeBill(txnUid: string) {
    const back = `${pathname}?${new URLSearchParams({ [TXN_PARAM]: txnUid }).toString()}`
    const from = new URLSearchParams({ [FROM_PARAM]: txnUid }).toString()
    void navigate(`/bills/new?${from}`, { state: { back } })
  }

  function recur(row: RegisterRow) {
    if (row.uid && canRecur(row)) askUnsaved(() => makeBill(row.uid as string))
  }

  // Not offered on a row that no bill can be made from, so far as that row is loaded.
  const edited = rows.find((r) => r.uid === form.editing)
  const recurEdited = billable && (!edited || canRecur(edited)) ? makeBill : undefined

  function openMenu(row: RegisterRow, at: Box, from: HTMLElement | null) {
    setMenu({ uid: row.uid, at, from })
    setMenuOpened(true)
  }

  function editRow(row: RegisterRow) {
    setStartSplit(false)
    form.edit(row)
  }

  /** A move takes the transaction from under an editor open on it. */
  function moveOrCopy(row: RegisterRow, action: 'move' | 'copy') {
    if (action === 'move' && form.editing === row.uid) {
      askUnsaved(() => {
        form.endEdit()
        askMoveCopy(row, action)
      })
    } else {
      askMoveCopy(row, action)
    }
  }

  const options = onFind && (
    <Button
      size="xs"
      variant="default"
      disabled={!form.shown || form.editing !== undefined}
      aria-haspopup="menu"
      aria-expanded={menuOpened}
      onPointerDown={() => {
        optionsPressed.current = menuOpened
      }}
      onClick={(e) => {
        const closed = optionsPressed.current
        optionsPressed.current = false
        if (form.shown && !closed) {
          openMenu(form.shown, e.currentTarget.getBoundingClientRect(), e.currentTarget)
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
            <Text size="sm">
              {readFailure(t, t('register.entry.accountsFailed'), accounts.error)}
            </Text>
            <Button size="xs" variant="default" onClick={() => void accounts.refetch()}>
              {t('register.retry')}
            </Button>
          </Group>
        </Alert>
      )}
      {ctx && (
        <div onFocus={form.onFocus}>
          {form.editing ? (
            <EditEntry
              key={`edit-${form.editing}-${form.reloads}`}
              uid={form.editing}
              ctx={ctx}
              accounts={accountList}
              autoFocus
              startSplit={startSplit}
              options={options}
              onDirty={form.onDirty}
              onRecur={recurEdited}
              onSaved={form.endEdit}
              onCancel={form.endEdit}
              onDelete={form.removeEdited}
            />
          ) : form.shown ? (
            <ViewEntry
              row={form.shown}
              ctx={ctx}
              onNew={newEntries ? form.startNew : undefined}
              onEdit={(split) => {
                setStartSplit(split)
                form.editShown()
              }}
              options={options}
            />
          ) : newEntries ? (
            <EntryForm
              key={`new-${form.entries}`}
              initial={emptyDraft(entryDate, ctx.currency, typeNames(ctx.kind) && 'out')}
              ctx={ctx}
              accounts={accountList}
              autoFocus={form.focusEntry}
              options={options}
              onDirty={form.onDirty}
              onRecur={billable ? makeBill : undefined}
              onSaved={(_, draft) => {
                setEntryDate(draft.postedOn)
                form.startNew()
              }}
              onCancel={form.startNew}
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
          onDelete={form.remove}
          onGoTo={(accountUid, txnUid) =>
            askUnsaved(() => void navigate(atTransaction(accountUid, txnUid)))
          }
          onMark={markAs}
          onMoveCopy={moveOrCopy}
          onRecur={recur}
          canRecur={canRecur}
          canMove={takesMoves(accountList.find((a) => a.uid === uid))}
          canMark={canMark}
          onFind={onFind}
        />
      )}
      {markDialogs}
      {moveCopyDialog}
      {unsavedQuestion}
      {form.dialogs}
    </>
  )

  return {
    select: form.select,
    edit: editRow,
    remove: form.remove,
    recur,
    openMenu: (row, at) => openMenu(row, at, gridRef.current),
    element,
    ctx,
  }
}
