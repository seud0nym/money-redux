import { Alert, Button, Group, Loader, Text, TextInput } from '@mantine/core'
import { useDebouncedValue } from '@mantine/hooks'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import type { FormEvent, Ref } from 'react'
import { useTranslation } from 'react-i18next'
import { readFailure } from '../api/errors'
import { useMinorUnits } from '../api/useCurrencies'
import type { Start } from './place'
import { usePages } from './useRegister'
import type { Jump, PageSource, Range } from './useRegister'

/** How long typing in the filter pauses before the list is searched. */
const DEBOUNCE_MS = 200

const NO_ROWS: never[] = []

/**
 * An account's list of transactions with what narrows it: a text, a range of dates and a jump to a
 * date. {@link ListControls} shows those; `grid` is what the grid of its rows needs.
 *
 * @param start the transaction to open at, rather than the newest rows
 */
export function usePagedList<Row extends { uid?: string; postedOn?: string }>(
  source: PageSource<Row>,
  uid: string,
  start?: Start,
) {
  const [dates, setDates] = useState<Omit<Range, 'q'>>({})
  const [jump, setJump] = useState<Jump | undefined>(
    start && start !== 'not-found' ? { uid: start.uid, date: start.date, seq: 0 } : undefined,
  )
  // Whether the transaction to open at was there, once what was read has told.
  const [arrival, setArrival] = useState<'found' | 'missed' | undefined>(
    start === 'not-found' ? 'missed' : undefined,
  )
  // Counts every jump, and is never reset: a repeated jump is always a new read.
  const jumps = useRef(0)
  const [text, setText] = useState('')
  const [q] = useDebouncedValue(text.trim(), DEBOUNCE_MS)
  const range: Range = { ...dates, q: q || undefined }

  const query = usePages(source, uid, range, jump)
  const { fetchPreviousPage, fetchNextPage } = query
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
  const pages = query.data?.pages
  const read = useMemo(() => (pages ?? []).flatMap((p) => p.rows ?? []), [pages])
  // More rows of the date jumped to than a page holds, without the transaction to open at: the list is
  // not shown until they are read, as it goes to that one only when it opens.
  const awaited = arrival === undefined ? jump?.uid : undefined
  const there = read.some((r) => r.uid === awaited)
  const unread =
    awaited !== undefined && !there && query.hasNextPage && read.at(-1)?.postedOn === jump?.date
  const seeking = unread && !failedNext
  if (awaited !== undefined && pages && !unread && !query.isPlaceholderData) {
    // Deleted or moved to another date since its date was read: the newest rows, as when it is not
    // found at all. A filter typed by now may be what hides it.
    const gone = !there && !q
    setArrival(gone ? 'missed' : 'found')
    if (gone) setJump(undefined)
  }
  const rows = unread ? NO_ROWS : read
  // The read whose rows are on screen: the last one, while a changed filter is read.
  const [shownKey, setShownKey] = useState(readKey)
  if (shownKey !== readKey && !query.isPlaceholderData) setShownKey(readKey)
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
  const seekOn = seeking && !query.isFetching
  useEffect(() => {
    if (seekOn) void loadNext()
  }, [seekOn, loadNext])

  /** Clears the failures, so the grid reads on at the edge it is near; or reads afresh. */
  function retry() {
    setFailed({ key: '', previous: false, next: false })
    // A failed refetch leaves the old pages in place with the query in error: read them again.
    // A failed page read is retried by the grid itself, without rereading the loaded pages. The
    // query's own error says which kind failed last; the flags may be left from an earlier read.
    const pageReadFailed = query.isFetchPreviousPageError || query.isFetchNextPageError
    if (!pages || (query.isError && !pageReadFailed)) void query.refetch()
  }

  const more = query.hasPreviousPage || query.hasNextPage
  return {
    rows,
    /** The account's currency; undefined until there is a list to show. */
    currency: pages && !unread ? (pages[0]?.currency ?? '') : undefined,
    /** The kind of account, if the list gives it. */
    kind: pages?.[0]?.kind,
    /** Changes with every read shown: a new one lands afresh. */
    shownKey,
    grid: {
      rows,
      landing: pages?.[0]?.landing ?? 'end',
      hasPrevious: query.hasPreviousPage && !failedPrevious,
      hasNext: query.hasNextPage && !failedNext,
      loading: query.isFetching,
      loadPrevious,
      loadNext,
      startAt: jump?.uid,
    } as const,
    empty: pages !== undefined && rows.length === 0 && !more && !query.isFetching,
    searched: q !== '',
    controls: {
      text,
      setText,
      dates,
      setEnd: (end: keyof typeof dates, value: string) => {
        setDates((r) => ({ ...r, [end]: value || undefined }))
        setJump(undefined)
      },
      jumpTo: (date: string) => {
        jumps.current += 1
        setJump({ date, seq: jumps.current })
      },
      notFound: arrival === 'missed',
      pending: query.isPending || seeking,
      loadingMore:
        query.isFetchingPreviousPage || query.isFetchingNextPage || query.isPlaceholderData,
      failed: query.isError || failedPrevious || failedNext,
      error: query.error,
      retry,
    },
  }
}

export interface ListControlsProps {
  controls: ReturnType<typeof usePagedList>['controls']
  /** Whether the list can be searched for a text. */
  search?: boolean
  /** The field for that text. */
  filterRef?: Ref<HTMLInputElement>
}

/** What narrows a list, above it, and how reading it goes. */
export function ListControls({ controls: c, search = false, filterRef }: ListControlsProps) {
  const { t } = useTranslation()
  const units = useMinorUnits()
  const [jumpDate, setJumpDate] = useState('')

  function onJump(e: FormEvent) {
    e.preventDefault()
    if (jumpDate) c.jumpTo(jumpDate)
  }

  return (
    <>
      <Group align="end" wrap="wrap">
        {search && (
          <TextInput
            ref={filterRef}
            label={t('register.filter')}
            value={c.text}
            onChange={(e) => c.setText(e.currentTarget.value)}
          />
        )}
        <TextInput
          type="date"
          label={t('register.from')}
          value={c.dates.from ?? ''}
          onChange={(e) => c.setEnd('from', e.currentTarget.value)}
        />
        <TextInput
          type="date"
          label={t('register.to')}
          value={c.dates.to ?? ''}
          onChange={(e) => c.setEnd('to', e.currentTarget.value)}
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
        {c.loadingMore && <Loader size="sm" aria-label={t('register.loadingMore')} />}
      </Group>
      {c.notFound && <Alert color="yellow">{t('register.txnNotFound')}</Alert>}
      {c.failed && <Failed error={c.error} onRetry={c.retry} />}
      {(c.pending || units.isPending) && <Loader aria-label={t('register.loading')} />}
      {units.isError && <Failed onRetry={() => void units.refetch()} />}
    </>
  )
}

function Failed({ error, onRetry }: { error?: unknown; onRetry: () => void }) {
  const { t } = useTranslation()
  return (
    <Alert color="red">
      <Group justify="space-between">
        <Text size="sm">{readFailure(t, t('register.failed'), error)}</Text>
        <Button size="xs" variant="default" onClick={onRetry}>
          {t('register.retry')}
        </Button>
      </Group>
    </Alert>
  )
}
