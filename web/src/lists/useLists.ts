import {
  keepPreviousData,
  useInfiniteQuery,
  useMutation,
  useQuery,
  useQueryClient,
} from '@tanstack/react-query'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import type { components } from '../api/schema'

export type PayeeItem = components['schemas']['PayeeItem']
export type PayeeDetail = components['schemas']['PayeeDetail']
export type PayeeInput = components['schemas']['PayeeInput']
export type CategoryItem = components['schemas']['CategoryItem']
export type CategoryDetail = components['schemas']['CategoryDetail']

/** The most the server returns in one list. */
export const PAGE = 200

async function payeePage(
  q: string,
  includeHidden: boolean,
  offset: number,
  signal: AbortSignal,
  limit: number = PAGE,
): Promise<PayeeItem[]> {
  const { data, error } = await api.GET('/api/payees', {
    params: {
      query: {
        q: q || undefined,
        includeHidden: includeHidden || undefined,
        limit,
        offset,
      },
    },
    signal,
  })
  if (error || !data) throw apiError(error)
  return data.payees ?? []
}

/**
 * The payees, a page at a time: a book can hold thousands. `start` is where in the list to begin;
 * the pages before it load backwards from there. A new `jump` starts again, at the same place too.
 */
export function usePayeePages(q: string, includeHidden: boolean, start: number, jump: number) {
  return useInfiniteQuery({
    queryKey: ['payees', 'manage', q, includeHidden, start, jump],
    queryFn: ({ pageParam, signal }) =>
      payeePage(q, includeHidden, pageParam.offset, signal, pageParam.limit),
    initialPageParam: { offset: start, limit: PAGE },
    getNextPageParam: (last, _pages, { offset, limit }) =>
      last.length === limit ? { offset: offset + limit, limit: PAGE } : undefined,
    getPreviousPageParam: (_first, _pages, { offset }) => {
      if (offset === 0) return undefined
      const previous = Math.max(0, offset - PAGE)
      return { offset: previous, limit: offset - previous }
    },
    placeholderData: keepPreviousData,
  })
}

/** Where each initial starts in the unsearched list. */
export function usePayeeLetters(includeHidden: boolean) {
  return useQuery({
    queryKey: ['payees', 'letters', includeHidden],
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/payees/letters', {
        params: { query: { includeHidden: includeHidden || undefined } },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data.letters ?? []
    },
    placeholderData: keepPreviousData,
  })
}

/** The first page of payees matching `q`, hidden ones included: what a merge can go into. */
export function useMergeTargets(q: string) {
  return useQuery({
    queryKey: ['payees', 'targets', q],
    queryFn: ({ signal }) => payeePage(q, true, 0, signal),
    placeholderData: keepPreviousData,
  })
}

/** Every matching category: a book has hundreds at most, and a tree cut short would mislead. */
export function useAllCategories(q: string, includeHidden: boolean) {
  return useQuery({
    queryKey: ['categories', 'all', q, includeHidden],
    queryFn: async ({ signal }) => {
      const all: CategoryItem[] = []
      for (;;) {
        const { data, error } = await api.GET('/api/categories', {
          params: {
            query: {
              q: q || undefined,
              includeHidden: includeHidden || undefined,
              limit: PAGE,
              offset: all.length,
            },
          },
          signal,
        })
        if (error || !data) throw apiError(error)
        const page = data.categories ?? []
        all.push(...page)
        if (page.length < PAGE) return all
      }
    },
    placeholderData: keepPreviousData,
  })
}

async function readPayee(uid: string): Promise<PayeeDetail> {
  const { data, error } = await api.GET('/api/payees/{uid}', { params: { path: { uid } } })
  if (error || !data) throw apiError(error)
  return data
}

async function readCategory(uid: string): Promise<CategoryDetail> {
  const { data, error } = await api.GET('/api/categories/{uid}', { params: { path: { uid } } })
  if (error || !data) throw apiError(error)
  return data
}

// A dialog keeps the version it first read, so each opening reads afresh.
const FRESH = { gcTime: 0, staleTime: Infinity, retry: false } as const

export function usePayee(uid: string) {
  return useQuery({ queryKey: ['payee', uid], queryFn: () => readPayee(uid), ...FRESH })
}

export function useCategory(uid: string) {
  return useQuery({ queryKey: ['category', uid], queryFn: () => readCategory(uid), ...FRESH })
}

/**
 * A rename or a merge shows in registers, bills, the forecast and reports, so everything is read
 * again, after a refusal too.
 */
function useListMutation<T>(mutationFn: (input: T) => Promise<void>) {
  const client = useQueryClient()
  return useMutation({ mutationFn, onSettled: () => void client.invalidateQueries() })
}

export function useSavePayee() {
  return useListMutation(
    async ({ uid, version, body }: { uid: string; version: number; body: PayeeInput }) => {
      const { error } = await api.PUT('/api/payees/{uid}', {
        params: { path: { uid }, query: { version } },
        body,
      })
      if (error) throw apiError(error)
    },
  )
}

export function useSaveCategory() {
  return useListMutation(
    async (input: { uid: string; version: number; name: string; hidden: boolean }) => {
      const { error } = await api.PUT('/api/categories/{uid}', {
        params: { path: { uid: input.uid }, query: { version: input.version } },
        body: { name: input.name, hidden: input.hidden },
      })
      if (error) throw apiError(error)
    },
  )
}

/** The editable fields as read, for a save that changes some of them: a save replaces them all. */
export function payeeInput(p: PayeeDetail): PayeeInput {
  return {
    name: p.name ?? '',
    hidden: p.hidden,
    defaultCategoryUid: p.defaultCategoryUid ?? null,
    notes: p.notes ?? null,
    aliases: p.aliases ?? [],
  }
}

/** Reads the payee and sends it back with the flag changed, at the version read. */
export function useHidePayee() {
  return useListMutation(async ({ uid, hidden }: { uid: string; hidden: boolean }) => {
    const read = await readPayee(uid)
    const { error } = await api.PUT('/api/payees/{uid}', {
      params: { path: { uid }, query: { version: read.version } },
      body: { ...payeeInput(read), hidden },
    })
    if (error) throw apiError(error)
  })
}

export function useHideCategory() {
  return useListMutation(async ({ uid, hidden }: { uid: string; hidden: boolean }) => {
    const read = await readCategory(uid)
    const { error } = await api.PUT('/api/categories/{uid}', {
      params: { path: { uid }, query: { version: read.version } },
      body: { name: read.name ?? '', hidden },
    })
    if (error) throw apiError(error)
  })
}

type Merge = { uid: string; version: number; intoUid: string }

export function useMergePayee() {
  return useListMutation(async ({ uid, version, intoUid }: Merge) => {
    const { error } = await api.POST('/api/payees/{uid}/merge', {
      params: { path: { uid }, query: { version } },
      body: { intoUid },
    })
    if (error) throw apiError(error)
  })
}

export function useMergeCategory() {
  return useListMutation(async ({ uid, version, intoUid }: Merge) => {
    const { error } = await api.POST('/api/categories/{uid}/merge', {
      params: { path: { uid }, query: { version } },
      body: { intoUid },
    })
    if (error) throw apiError(error)
  })
}

export function useMoveCategory() {
  return useListMutation(
    async ({
      uid,
      version,
      parentUid,
    }: {
      uid: string
      version: number
      parentUid: string | null
    }) => {
      const { error } = await api.POST('/api/categories/{uid}/move', {
        params: { path: { uid }, query: { version } },
        body: { parentUid },
      })
      if (error) throw apiError(error)
    },
  )
}
