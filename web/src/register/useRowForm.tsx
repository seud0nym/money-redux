import { Alert, Button, Group, Modal, Stack, Text } from '@mantine/core'
import { useCallback, useEffect, useRef, useState } from 'react'
import type { FocusEvent, ReactNode, RefObject } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { ReconciledQuestion, reconciledChange } from './reconciled'
import type { ReconciledChange } from './reconciled'
import { isStale } from './useEntry'
import type { Deletion } from './useEntry'

/** What the form under a list needs of a row. */
export interface FormRow {
  uid?: string
  version: number
}

/** A row to open in the form: to edit, or else to show. */
interface Opening<Row> {
  row: Row
  edit: boolean
}

export interface RowFormOptions<Row> {
  /** The list, which takes focus back when an edit ends. */
  gridRef: RefObject<HTMLDivElement | null>
  /** What is in it. */
  rows: Row[]
  /** The uid of a row to show first, if it is in the list once that is read. */
  show?: string
  /** Whether the new entry takes the focus when the page opens, if nothing has it. */
  focus?: boolean
  /** Told, as a stable function, whether something not yet saved is typed. */
  onTyped?: (typed: boolean) => void
  /** Deletes a transaction: the mutation, and what is asked first. */
  remove: {
    mutate: (
      deletion: Deletion,
      then: { onSuccess: () => void; onError: (err: unknown) => void },
    ) => void
    reset: () => void
    error: unknown
    isError: boolean
    isPending: boolean
  }
  deleteQuestion: string
  /** Reads the list afresh, and forgets what was read of a transaction. */
  refresh: (uid?: string) => void
  /** Every account, to name those with a reconciled transaction. */
  accounts: { uid?: string; name?: string }[]
}

/**
 * What the form under a list of transactions holds: a new one, the row selected, or the row being
 * edited. Asks before what is typed would be lost, and before a row is deleted.
 */
export function useRowForm<Row extends FormRow>({
  gridRef,
  rows,
  show,
  focus = false,
  onTyped,
  remove,
  deleteQuestion,
  refresh,
  accounts,
}: RowFormOptions<Row>) {
  const { t } = useTranslation()
  const [editing, setEditing] = useState<string>()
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
  const [leaving, setLeaving] = useState<Opening<Row>>()
  const lastField = useRef<HTMLElement>(undefined)
  // The uid being edited now: a delete that finishes late must not close another row's editor.
  const editingUid = useRef<string | undefined>(undefined)
  useEffect(() => {
    editingUid.current = editing
  }, [editing])
  // The transaction to delete, and whether the editor asked (else the grid did).
  const [deleting, setDeleting] = useState<Deletion & { fromEditor: boolean }>()
  // What the delete does to reconciled transactions, once the server has asked.
  const [reconciled, setReconciled] = useState<ReconciledChange>()
  // Counts the editor's reloads after a stale delete, so it reads the transaction afresh.
  const [reloads, setReloads] = useState(0)
  // Counts the new entries started, so each starts afresh.
  const [entries, setEntries] = useState(0)
  // Whether a new entry row takes focus: when asked for, and after another is saved or cancelled,
  // but not when it is there because the row shown has gone.
  const [focusEntry, setFocusEntry] = useState<boolean | 'idle'>(focus && 'idle')

  function open({ row, edit }: Opening<Row>) {
    setSelected(row.uid)
    setEditing(edit ? row.uid : undefined)
    setFocusEntry(false)
  }

  /** Opens a row, unless it is being edited already; asks first if something typed would go. */
  function openAsking(opening: Opening<Row>) {
    if (editing && opening.row.uid === editing) return
    if (dirty.current) setLeaving(opening)
    else open(opening)
  }

  const focusLast = () => lastField.current?.focus()

  function keepTyping() {
    setLeaving(undefined)
    focusLast()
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

  const dialogs: ReactNode = (
    <>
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
            <ReconciledQuestion change={reconciled} accounts={accounts} />
          ) : (
            <Text size="sm">{deleteQuestion}</Text>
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
    /** The row shown, and the uid of the one being edited; a new entry when there is neither. */
    shown,
    editing,
    /** Keys for an editor and a new entry, which start afresh as these change. */
    reloads,
    entries,
    focusEntry,
    /** For the form: told whether anything is typed in it. */
    onDirty,
    /** For the element around the form, so that the focus can go back to its last field. */
    onFocus: (e: FocusEvent<HTMLElement>) => {
      lastField.current = e.target
    },
    focusLast,
    /** As {@link EntryPanel.select}. */
    select: (row: Row, quietly?: boolean) => {
      if (!quietly || !dirty.current) openAsking({ row, edit: false })
    },
    edit: (row: Row) => openAsking({ row, edit: true }),
    remove: (row: Row) => askDelete(row.uid, row.version, false),
    /** Edits the row shown, which has nothing typed to lose. */
    editShown: () => {
      if (shown) open({ row: shown, edit: true })
    },
    removeEdited: (version: number) => askDelete(editing, version, true),
    startNew,
    endEdit,
    /** Reads a transaction changed by something else again, if it is being edited and nothing is typed. */
    reread: (uid: string) => {
      if (editingUid.current !== uid || dirty.current) return
      refresh(uid)
      setReloads((n) => n + 1)
    },
    dialogs,
  }
}
