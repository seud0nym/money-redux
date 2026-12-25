import {
  Alert,
  Anchor,
  Button,
  Group,
  Loader,
  Modal,
  Stack,
  Text,
  TextInput,
  Title,
} from '@mantine/core'
import { useCallback, useDeferredValue, useEffect, useMemo, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { Link, useParams } from 'react-router-dom'
import { useAccount, useAccounts } from '../accounts/useAccounts'
import { errorText } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import { today } from '../lib/date'
import { useFormatLocale } from '../settings/FormatSettings'
import { emptyDraft } from './draft'
import type { EntryContext } from './draft'
import { EditEntry, EntryForm } from './EntryForm'
import { matchesText } from './filter'
import { ReconciledQuestion, reconciledChange } from './reconciled'
import type { ReconciledChange } from './reconciled'
import { RegisterGrid } from './RegisterGrid'
import classes from './RegisterPage.module.css'
import { isStale, useDeleteTxn, useRefresh } from './useEntry'
import type { Deletion } from './useEntry'
import { useRegister } from './useRegister'
import type { Jump, RegisterRow, Range } from './useRegister'

/**
 * One account's register, opening at the newest rows, with the entry row under it: a new
 * transaction, or the row being edited (Enter or a double click on a row; Delete deletes one).
 */
export function RegisterPage() {
  const { uid = '' } = useParams()
  // Keyed by account, so that nothing selected, edited or typed in one account's register is
  // carried into another's.
  return <AccountRegister key={uid} uid={uid} />
}

function AccountRegister({ uid }: { uid: string }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const account = useAccount(uid)
  const units = useMinorUnits()
  const minorUnits = units.data

  const [range, setRange] = useState<Range>({})
  const [jump, setJump] = useState<Jump>()
  // Counts every jump, and is never reset: a repeated jump is always a new read.
  const jumps = useRef(0)
  const [jumpDate, setJumpDate] = useState('')
  const [text, setText] = useState('')
  const needle = useDeferredValue(text.trim().toLocaleLowerCase(locale))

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
  const [entryDate, setEntryDate] = useState(today)
  // Counts the new entries started, so each starts afresh.
  const [entries, setEntries] = useState(0)
  // Whether a new entry row takes focus: after a new entry is saved or cancelled, not after an
  // edit ends, which gives focus back to the grid.
  const [focusEntry, setFocusEntry] = useState(false)
  const gridRef = useRef<HTMLDivElement>(null)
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

  const register = useRegister(uid, range, jump)
  const { fetchPreviousPage, fetchNextPage } = register
  // Which way a page read failed, for this read only. Automatic reading stops that way until the
  // user tries again, so a failing server is not asked again and again.
  const readKey = JSON.stringify([uid, range, jump?.seq ?? 0])
  const [failed, setFailed] = useState({ key: '', previous: false, next: false })
  const failedPrevious = failed.key === readKey && failed.previous
  const failedNext = failed.key === readKey && failed.next
  // The read on screen now, so that a page read that ends after the read has changed records
  // nothing: its result may describe the newer read.
  const currentKey = useRef(readKey)
  useEffect(() => {
    currentKey.current = readKey
  }, [readKey])
  const pages = register.data?.pages
  const rows = useMemo(
    () => (pages ?? []).flatMap((p) => p.rows ?? []).filter((r) => matchesText(r, needle, locale)),
    [pages, needle, locale],
  )
  // A call while a read is under way is ignored rather than restarting it, so a fast scroll that
  // asks twice reads once.
  const loadPrevious = useCallback(async () => {
    const result = await fetchPreviousPage({ cancelRefetch: false })
    if (result.isFetchPreviousPageError && currentKey.current === readKey) {
      setFailed((f) => ({ key: readKey, previous: true, next: f.key === readKey && f.next }))
    }
  }, [fetchPreviousPage, readKey])
  const loadNext = useCallback(async () => {
    const result = await fetchNextPage({ cancelRefetch: false })
    if (result.isFetchNextPageError && currentKey.current === readKey) {
      setFailed((f) => ({ key: readKey, previous: f.key === readKey && f.previous, next: true }))
    }
  }, [fetchNextPage, readKey])

  /** Clears the failures, so the grid reads on at the edge it is near; or reads afresh. */
  function retry() {
    setFailed({ key: '', previous: false, next: false })
    // A failed refetch leaves the old pages in place with the query in error: read them again.
    // A failed page read is retried by the grid itself, without rereading the loaded pages. The
    // query's own error says which kind failed last; the flags may be left from an earlier read.
    const pageReadFailed = register.isFetchPreviousPageError || register.isFetchNextPageError
    if (!pages || (register.isError && !pageReadFailed)) void register.refetch()
  }

  function setEnd(end: keyof Range, value: string) {
    setRange((r) => ({ ...r, [end]: value || undefined }))
    setJump(undefined)
  }

  function onJump(e: FormEvent) {
    e.preventDefault()
    if (!jumpDate) return
    jumps.current += 1
    setJump({ date: jumpDate, seq: jumps.current })
  }

  const more = register.hasPreviousPage || register.hasNextPage
  const empty = pages !== undefined && rows.length === 0 && !more && !register.isFetching

  return (
    <Stack className={classes.page}>
      <Group justify="space-between">
        <Title order={1}>{account.data?.name ?? t('register.title')}</Title>
        {account.data && (
          <Anchor
            component={Link}
            to={`/accounts/${uid}/edit`}
            aria-label={t('accounts.editNamed', { name: account.data.name })}
          >
            {t('accounts.edit')}
          </Anchor>
        )}
      </Group>
      <Group align="end" wrap="wrap">
        <TextInput
          label={t('register.filter')}
          value={text}
          onChange={(e) => setText(e.currentTarget.value)}
        />
        <TextInput
          type="date"
          label={t('register.from')}
          value={range.from ?? ''}
          onChange={(e) => setEnd('from', e.currentTarget.value)}
        />
        <TextInput
          type="date"
          label={t('register.to')}
          value={range.to ?? ''}
          onChange={(e) => setEnd('to', e.currentTarget.value)}
        />
        <Group component="form" align="end" gap="xs" onSubmit={onJump}>
          <TextInput
            type="date"
            label={t('register.jumpTo')}
            value={jumpDate}
            onChange={(e) => setJumpDate(e.currentTarget.value)}
          />
          <Button type="submit" variant="default">
            {t('register.jump')}
          </Button>
        </Group>
        {(register.isFetchingPreviousPage || register.isFetchingNextPage) && (
          <Loader size="sm" aria-label={t('register.loadingMore')} />
        )}
      </Group>
      {(register.isError || failedPrevious || failedNext) && (
        <Alert color="red">
          <Group justify="space-between">
            <Text size="sm">{t('register.failed')}</Text>
            <Button size="xs" variant="default" onClick={retry}>
              {t('register.retry')}
            </Button>
          </Group>
        </Alert>
      )}
      {(register.isPending || units.isPending) && <Loader aria-label={t('register.loading')} />}
      {units.isError && (
        <Alert color="red">
          <Group justify="space-between">
            <Text size="sm">{t('register.failed')}</Text>
            <Button size="xs" variant="default" onClick={() => void units.refetch()}>
              {t('register.retry')}
            </Button>
          </Group>
        </Alert>
      )}
      {pages && minorUnits && (
        <>
          <RegisterGrid
            // A new read lands afresh.
            key={readKey}
            rows={rows}
            currency={pages?.[0]?.currency ?? ''}
            digits={minorUnits(pages?.[0]?.currency ?? '')}
            locale={locale}
            landing={pages?.[0]?.landing ?? 'end'}
            hasPrevious={register.hasPreviousPage && !failedPrevious}
            hasNext={register.hasNextPage && !failedNext}
            loading={register.isFetching}
            loadPrevious={loadPrevious}
            loadNext={loadNext}
            onEdit={setEditing}
            onDelete={(row) => askDelete(row.uid, row.version, false)}
            gridRef={gridRef}
          />
          {empty && (
            <Text c="dimmed">{needle ? t('register.noMatches') : t('register.empty')}</Text>
          )}
        </>
      )}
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
    </Stack>
  )
}
