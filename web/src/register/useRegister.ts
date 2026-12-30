import { useInfiniteQuery } from '@tanstack/react-query'
import { api } from '../api/client'
import type { components } from '../api/schema'
import { dayBefore } from '../lib/date'

export type RegisterRow = components['schemas']['RegisterRow']

/** Rows per request: big enough that a fast scroll rarely waits, well under the server's 500. */
export const PAGE_SIZE = 200

/** Which rows to read: a date range, `YYYY-MM-DD`, both ends inclusive, and a text they hold. */
export interface Range {
  from?: string
  to?: string
  q?: string
}

/** Which rows a request reads. Cursor reads use the range; the others narrow it at a date. */
export type PageParam =
  | { read: 'newest' }
  | { read: 'from'; date: string; jump?: true }
  | { read: 'before'; date: string }
  | { read: 'cursor'; cursor: string; direction: 'forward' | 'backward' }

/** A page of any list of an account's transactions. */
interface Page<Row> {
  rows?: Row[]
  /** The kind of account, where the list gives it. */
  kind?: string
  currency?: string
  prevCursor?: string | null
  nextCursor?: string | null
}

/** One request for a page of an account's transactions. */
type GetPage<Row> = (
  uid: string,
  query: Range & { cursor?: string; direction: string },
  signal?: AbortSignal,
) => Promise<Page<Row>>

/** A paged list of an account's transactions: how it is read, and its name in the query cache. */
export interface PageSource<Row> {
  key: string
  get: GetPage<Row>
}

/** A page with what to read before and after it, and where the grid lands when it is the first. */
export interface LoadedPage<Row> extends Page<Row> {
  prev?: PageParam
  next?: PageParam
  landing: 'start' | 'end'
}

/** A jump to a date; `seq` makes a repeated jump to the same date a new read. */
export interface Jump {
  date: string
  seq: number
  /** The transaction on that date to open at. */
  uid?: string
}

const getRegister: GetPage<RegisterRow> = async (uid, query, signal) => {
  const { data, error } = await api.GET('/api/accounts/{uid}/register', {
    params: { path: { uid }, query: { ...query, limit: PAGE_SIZE } },
    signal,
  })
  if (error || !data) throw new Error('register')
  return data
}

/** A page with the reads its own cursors give on each side. */
function linked<Row>(page: Page<Row>, landing: 'start' | 'end'): LoadedPage<Row> {
  return {
    ...page,
    prev: page.prevCursor
      ? { read: 'cursor', cursor: page.prevCursor, direction: 'backward' }
      : undefined,
    next: page.nextCursor
      ? { read: 'cursor', cursor: page.nextCursor, direction: 'forward' }
      : undefined,
    landing,
  }
}

/**
 * Reads one page. A jump reads forward from its date with the range narrowed to start there, so
 * that page's `prevCursor` is always null; the rows before it are read backward with the range
 * narrowed to end the day before. A cursor is a row's key, valid with any range, so from then on
 * both directions page through the full range.
 */
async function readPageOf<Row>(
  source: GetPage<Row>,
  uid: string,
  range: Range,
  param: PageParam,
  signal?: AbortSignal,
): Promise<LoadedPage<Row>> {
  const get = (query: Parameters<GetPage<Row>>[1]) => source(uid, query, signal)
  switch (param.read) {
    case 'newest':
      return linked(await get({ ...range, direction: 'backward' }), 'end')
    case 'from': {
      const start = range.from && range.from > param.date ? range.from : param.date
      const page = await get({ ...range, from: start, direction: 'forward' })
      if (param.jump && !page.rows?.length) {
        // Nothing on or after the date jumped to: open at the newest rows instead. Only a jump does
        // this; as the link on from the page before a jump, an empty page is the answer.
        return linked(await get({ ...range, direction: 'backward' }), 'end')
      }
      return {
        ...linked(page, 'start'),
        prev: !range.from || start > range.from ? { read: 'before', date: start } : undefined,
      }
    }
    case 'before':
      return {
        ...linked(await get({ ...range, to: dayBefore(param.date), direction: 'backward' }), 'end'),
        // This page ends the narrowed range, so its own nextCursor is null. A refetch rebuilds the
        // pages from the first by their next links, so link on to the jump's page explicitly.
        next: { read: 'from', date: param.date },
      }
    case 'cursor':
      return linked(
        await get({ ...range, cursor: param.cursor, direction: param.direction }),
        'end',
      )
  }
}

/** Reads one page of the register: {@link readPageOf}. */
export const readPage = (uid: string, range: Range, param: PageParam, signal?: AbortSignal) =>
  readPageOf(getRegister, uid, range, param, signal)

/** An account's register; a search looks in it too. */
export const REGISTER: PageSource<RegisterRow> = { key: 'register', get: getRegister }

/** A list's pages, which grow in both directions, from the newest rows or a jump. */
export function usePages<Row>(source: PageSource<Row>, uid: string, range: Range, jump?: Jump) {
  const { q, ...dates } = range
  const read = JSON.stringify([uid, dates.from, dates.to, jump])
  return useInfiniteQuery({
    queryKey: [source.key, read, q ?? null],
    // Passing the signal lets Query cancel a read nothing waits for any more: one for a selection
    // that was replaced, or for a register that was left. A cancelled read keeps no pages, so a
    // register opened again reads its newest rows afresh.
    queryFn: ({ pageParam, signal }) => readPageOf(source.get, uid, range, pageParam, signal),
    initialPageParam: (jump
      ? { read: 'from', date: jump.date, jump: true }
      : { read: 'newest' }) as PageParam,
    getPreviousPageParam: (first) => first.prev,
    getNextPageParam: (last) => last.next,
    // While a filter is typed, the rows of the last one stay until the new ones are read.
    placeholderData: (previous, previousQuery) =>
      previousQuery?.queryKey[1] === read ? previous : undefined,
    // No automatic rereads: a refetch replays every loaded page, which scrolling can make the whole
    // range. Leaving the page drops the pages, so opening it again reads the newest rows afresh.
    gcTime: 0,
    staleTime: Infinity,
    refetchOnReconnect: false,
  })
}
