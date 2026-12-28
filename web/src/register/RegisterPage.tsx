import { Alert, Button, Group, Loader, Stack, Text, TextInput, Title } from '@mantine/core'
import { useDebouncedValue, useHotkeys } from '@mantine/hooks'
import { IconPencil, IconScale } from '@tabler/icons-react'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { useParams, useSearchParams } from 'react-router-dom'
import { useAccount, useAccounts } from '../accounts/useAccounts'
import { useMinorUnits } from '../api/useCurrencies'
import { RowAction } from '../app/RowAction'
import { canReconcile } from '../reconcile/statement'
import { useFormatLocale } from '../settings/FormatSettings'
import { AccountSwitcher } from './AccountSwitcher'
import { TXN_PARAM } from './place'
import { RegisterGrid } from './RegisterGrid'
import classes from './RegisterPage.module.css'
import { isNotFound, useTxnPlace } from './useEntry'
import { useEntryPanel } from './useEntryPanel'
import { useRegister } from './useRegister'
import type { Jump, Range, RegisterRow } from './useRegister'

/** How long typing in the filter pauses before the register is searched. */
const DEBOUNCE_MS = 200

const NO_ROWS: RegisterRow[] = []

/**
 * One account's register, opening at the newest rows, with the entry row under it: a new
 * transaction, the row selected, or the row being edited (Enter or a double click on a row; Delete
 * deletes one). A row's menu has these and more. An address that names a transaction
 * ({@link TXN_PARAM}) opens the register at it.
 */
export function RegisterPage() {
  const { uid = '' } = useParams()
  const txn = useSearchParams()[0].get(TXN_PARAM)
  // Keyed by account, so that nothing selected, edited or typed in one account's register is
  // carried into another's.
  if (txn) return <RegisterAtTxn key={`${uid} ${txn}`} uid={uid} txn={txn} />
  return <AccountRegister key={uid} uid={uid} />
}

/** The register at one of its transactions, whose date is read first. */
function RegisterAtTxn({ uid, txn }: { uid: string; txn: string }) {
  const { t } = useTranslation()
  const { data, error, isPending, refetch } = useTxnPlace(txn)
  const missing = error ? isNotFound(error) : data?.accountUid !== uid
  // Kept from the first answer: the register opens once, however often the transaction is read.
  const [start, setStart] = useState<Start>()
  if (!start && !isPending) {
    if (missing) setStart('not-found')
    else if (data?.postedOn) setStart({ uid: txn, date: data.postedOn })
  }
  if (!start && error && !missing) {
    return (
      <Alert color="red">
        <Group justify="space-between">
          <Text size="sm">{t('register.failed')}</Text>
          <Button size="xs" variant="default" onClick={() => void refetch()}>
            {t('register.retry')}
          </Button>
        </Group>
      </Alert>
    )
  }
  if (!start) return <Loader aria-label={t('register.loading')} />
  return <AccountRegister uid={uid} start={start} />
}

/** The transaction to open a register at, or that it was not found. */
type Start = { uid: string; date: string } | 'not-found'

function AccountRegister({ uid, start }: { uid: string; start?: Start }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const account = useAccount(uid)
  const units = useMinorUnits()
  const minorUnits = units.data

  const [dates, setDates] = useState<Omit<Range, 'q'>>({})
  // Whether the transaction to open at was there, once what was read has told.
  const [arrival, setArrival] = useState<'found' | 'missed'>()
  const missed = start === 'not-found' || arrival === 'missed'
  const at = missed ? undefined : start
  const [jump, setJump] = useState<Jump | undefined>(at && { ...at, seq: 0 })
  // Counts every jump, and is never reset: a repeated jump is always a new read.
  const jumps = useRef(0)
  const [jumpDate, setJumpDate] = useState('')
  const [text, setText] = useState('')
  const [q] = useDebouncedValue(text.trim(), DEBOUNCE_MS)
  const range: Range = { ...dates, q: q || undefined }

  const gridRef = useRef<HTMLDivElement>(null)
  const filterRef = useRef<HTMLInputElement>(null)
  const find = () => {
    filterRef.current?.focus()
    filterRef.current?.select()
  }
  // The browser's own search would miss the rows out of view. Asked again from the filter, or from a
  // dialog, it is the browser's.
  useHotkeys(
    [
      [
        'mod+F',
        (e) => {
          const focused = document.activeElement
          if (focused === filterRef.current || focused?.closest('[role="dialog"]')) return
          e.preventDefault()
          find()
        },
        { preventDefault: false },
      ],
    ],
    [],
  )
  const accounts = useAccounts()
  const summary = accounts.data?.accounts?.find((a) => a.uid === uid)
  const reconcilable = account.data && summary && canReconcile(summary)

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
  const rows = useMemo(() => (pages ?? []).flatMap((p) => p.rows ?? []), [pages])
  // More rows of the date jumped to than a page holds, without the transaction to open at: the list is
  // not shown until they are read, as it goes to that one only when it opens.
  const awaited = arrival === undefined ? jump?.uid : undefined
  const there = rows.some((r) => r.uid === awaited)
  const unread =
    awaited !== undefined && !there && register.hasNextPage && rows.at(-1)?.postedOn === jump?.date
  const seeking = unread && !failedNext
  if (awaited !== undefined && pages && !unread && !register.isPlaceholderData) {
    // Deleted or moved to another date since its date was read: the newest rows, as when it is not
    // found at all. A filter typed by now may be what hides it.
    const gone = !there && !q
    setArrival(gone ? 'missed' : 'found')
    if (gone) setJump(undefined)
  }
  const panel = useEntryPanel(uid, gridRef, unread ? NO_ROWS : rows, {
    focus: !at,
    show: at?.uid,
    onFind: find,
  })
  // Opened at a transaction, the list has the focus, for its keys.
  const listed = pages !== undefined && !unread && minorUnits !== undefined
  useEffect(() => {
    if (at && listed && document.activeElement === document.body) {
      gridRef.current?.focus({ preventScroll: true })
    }
  }, [at, listed])
  // The read whose rows are on screen: the last one, while a changed filter is read.
  const [shownKey, setShownKey] = useState(readKey)
  if (shownKey !== readKey && !register.isPlaceholderData) setShownKey(readKey)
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
  const seekOn = seeking && !register.isFetching
  useEffect(() => {
    if (seekOn) void loadNext()
  }, [seekOn, loadNext])

  /** Clears the failures, so the grid reads on at the edge it is near; or reads afresh. */
  function retry() {
    setFailed({ key: '', previous: false, next: false })
    // A failed refetch leaves the old pages in place with the query in error: read them again.
    // A failed page read is retried by the grid itself, without rereading the loaded pages. The
    // query's own error says which kind failed last; the flags may be left from an earlier read.
    const pageReadFailed = register.isFetchPreviousPageError || register.isFetchNextPageError
    if (!pages || (register.isError && !pageReadFailed)) void register.refetch()
  }

  function setEnd(end: keyof typeof dates, value: string) {
    setDates((r) => ({ ...r, [end]: value || undefined }))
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
        <Title order={1}>
          <AccountSwitcher
            uid={uid}
            name={account.data?.name ?? summary?.name ?? t('register.title')}
          />
        </Title>
        <Group>
          {reconcilable && (
            <RowAction
              icon={IconScale}
              label={t('reconcile.startNamed', { name: account.data?.name ?? summary?.name ?? '' })}
              title={t('reconcile.start')}
              to={`/accounts/${uid}/reconcile`}
            />
          )}
          {account.data && (
            <RowAction
              icon={IconPencil}
              label={t('accounts.editNamed', { name: account.data.name })}
              title={t('accounts.edit')}
              to={`/accounts/${uid}/edit`}
            />
          )}
        </Group>
      </Group>
      <Group align="end" wrap="wrap">
        <TextInput
          ref={filterRef}
          label={t('register.filter')}
          value={text}
          onChange={(e) => setText(e.currentTarget.value)}
        />
        <TextInput
          type="date"
          label={t('register.from')}
          value={dates.from ?? ''}
          onChange={(e) => setEnd('from', e.currentTarget.value)}
        />
        <TextInput
          type="date"
          label={t('register.to')}
          value={dates.to ?? ''}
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
        {(register.isFetchingPreviousPage ||
          register.isFetchingNextPage ||
          register.isPlaceholderData) && (
          <Loader size="sm" aria-label={t('register.loadingMore')} />
        )}
      </Group>
      {missed && <Alert color="yellow">{t('register.txnNotFound')}</Alert>}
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
      {(register.isPending || seeking || units.isPending) && (
        <Loader aria-label={t('register.loading')} />
      )}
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
      {pages && !unread && minorUnits && (
        <>
          <RegisterGrid
            // A new read lands afresh.
            key={shownKey}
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
            onSelect={panel.select}
            onEdit={panel.edit}
            onDelete={panel.remove}
            onMenu={panel.openMenu}
            startAt={jump?.uid}
            gridRef={gridRef}
          />
          {empty && <Text c="dimmed">{q ? t('register.noMatches') : t('register.empty')}</Text>}
        </>
      )}
      {panel.element}
    </Stack>
  )
}
