import { useInfiniteQuery } from '@tanstack/react-query'
import { api } from '../api/client'
import type { components } from '../api/schema'
import { dayBefore } from '../lib/date'

export type RegisterRow = components['schemas']['RegisterRow']
type Page = components['schemas']['RegisterPage']

/** Rows per request: big enough that a fast scroll rarely waits, well under the server's 500. */
export const PAGE_SIZE = 200

/** A date range, `YYYY-MM-DD`, both ends inclusive and optional. */
export interface Range {
  from?: string
  to?: string
}

/** Which rows a request reads. Cursor reads use the range; the others narrow it at a date. */
export type PageParam =
  | { read: 'newest' }
  | { read: 'from'; date: string; jump?: true }
  | { read: 'before'; date: string }
  | { read: 'cursor'; cursor: string; direction: 'forward' | 'backward' }

/** A page with what to read before and after it, and where the grid lands when it is the first. */
export interface LoadedPage extends Page {
  prev?: PageParam
  next?: PageParam
  landing: 'start' | 'end'
}

/** A jump to a date; `seq` makes a repeated jump to the same date a new read. */
export interface Jump {
  date: string
  seq: number
}

async function get(uid: string, query: Range & { cursor?: string; direction: string }) {
  const { data, error } = await api.GET('/api/accounts/{uid}/register', {
    params: { path: { uid }, query: { ...query, limit: PAGE_SIZE } },
  })
  if (error || !data) throw new Error('register')
  return data
}

/** A page with the reads its own cursors give on each side. */
function linked(page: Page, landing: LoadedPage['landing']): LoadedPage {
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
export async function readPage(uid: string, range: Range, param: PageParam): Promise<LoadedPage> {
  switch (param.read) {
    case 'newest':
      return linked(await get(uid, { ...range, direction: 'backward' }), 'end')
    case 'from': {
      const start = range.from && range.from > param.date ? range.from : param.date
      const page = await get(uid, { from: start, to: range.to, direction: 'forward' })
      if (param.jump && !page.rows?.length) {
        // Nothing on or after the date jumped to: open at the newest rows instead. Only a jump does
        // this; as the link on from the page before a jump, an empty page is the answer.
        return linked(await get(uid, { ...range, direction: 'backward' }), 'end')
      }
      return {
        ...linked(page, 'start'),
        prev: !range.from || start > range.from ? { read: 'before', date: start } : undefined,
      }
    }
    case 'before':
      return {
        ...linked(
          await get(uid, { from: range.from, to: dayBefore(param.date), direction: 'backward' }),
          'end',
        ),
        // This page ends the narrowed range, so its own nextCursor is null. A refetch rebuilds the
        // pages from the first by their next links, so link on to the jump's page explicitly.
        next: { read: 'from', date: param.date },
      }
    case 'cursor':
      return linked(
        await get(uid, { ...range, cursor: param.cursor, direction: param.direction }),
        'end',
      )
  }
}

/** An account's register as pages that grow in both directions, from the newest rows or a jump. */
export function useRegister(uid: string, range: Range, jump?: Jump) {
  return useInfiniteQuery({
    queryKey: ['register', uid, range.from ?? null, range.to ?? null, jump ?? null],
    queryFn: ({ pageParam }) => readPage(uid, range, pageParam),
    initialPageParam: (jump
      ? { read: 'from', date: jump.date, jump: true }
      : { read: 'newest' }) as PageParam,
    getPreviousPageParam: (first) => first.prev,
    getNextPageParam: (last) => last.next,
    // No automatic rereads: a refetch replays every loaded page, which a filter can make the whole
    // range. Leaving the page drops the pages, so opening it again reads the newest rows afresh.
    gcTime: 0,
    staleTime: Infinity,
    refetchOnReconnect: false,
  })
}
