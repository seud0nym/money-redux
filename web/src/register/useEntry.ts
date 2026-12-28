import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import type { QueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { ApiError, apiError } from '../api/errors'
import type { components } from '../api/schema'

export type TxnDetail = components['schemas']['TxnDetail']
export type TxnInput = components['schemas']['TxnInput']
export type PayeeItem = components['schemas']['PayeeItem']
export type PayeeLast = components['schemas']['PayeeLast']
export type CategoryItem = components['schemas']['CategoryItem']

/** How many matches a picker shows. */
const PICKER_LIMIT = 20

/** Payees whose name or alias holds `q`, best match first; the first few when it is blank. */
export function usePayeeSearch(q: string) {
  return useQuery({
    queryKey: ['payees', q],
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/payees', {
        params: { query: { q: q || undefined, limit: PICKER_LIMIT } },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data.payees ?? []
    },
    placeholderData: (previous) => previous,
  })
}

/** Categories whose path (names joined by ":") holds `q`; the first few when it is blank. */
export function useCategorySearch(q: string) {
  return useQuery({
    queryKey: ['categories', q],
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/categories', {
        params: { query: { q: q || undefined, limit: PICKER_LIMIT } },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data.categories ?? []
    },
    placeholderData: (previous) => previous,
  })
}

export type CategoryKind = 'income' | 'expense'

/** The server's limit on a list, for the parents offered to a new category. */
const PARENT_LIMIT = 200

/** Categories of a kind whose path holds `q`, to choose a parent from. */
export function useCategoryParents(kind: CategoryKind, q: string) {
  return useQuery({
    queryKey: ['categories', 'parents', kind, q],
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/categories', {
        params: { query: { q: q || undefined, kind, limit: PARENT_LIMIT } },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data.categories ?? []
    },
    placeholderData: (previous, previousQuery) =>
      previousQuery?.queryKey[2] === kind ? previous : undefined,
  })
}

/** Creates a category; a top-level one needs its kind, a child takes its parent's. */
export function useCreateCategory() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async (body: components['schemas']['NewCategory']) => {
      const { data, error } = await api.POST('/api/categories', { body })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: () => void client.invalidateQueries({ queryKey: ['categories'] }),
  })
}

/**
 * What to fill in for a payee picked in the account: its latest transaction there or in another
 * account, or only a category (its default one, or that of a transaction in another currency).
 */
export async function readLast(payeeUid: string, accountUid: string): Promise<PayeeLast> {
  const { data, error } = await api.GET('/api/payees/{uid}/last', {
    params: { path: { uid: payeeUid }, query: { account: accountUid } },
  })
  if (error || !data) throw apiError(error)
  return data
}

/** One transaction with its lines, for editing. Read afresh each time an editor opens. */
export function useTxn(uid: string) {
  return useQuery({
    queryKey: ['transaction', uid],
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/transactions/{uid}', {
        params: { path: { uid } },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data
    },
    gcTime: 0,
    staleTime: 0,
    retry: false,
  })
}

/** What a save sends: a new transaction or a replacement. */
export interface Save {
  /** The transaction replaced; a new one when absent. */
  uid?: string
  /** The version of the transaction replaced, as read: the server refuses a stale one (`STALE`). */
  version?: number
  /** The question about reconciled transactions the user said yes to, when the server asked. */
  confirmReconciled?: number
  /** A name typed that matches no payee goes in `input.newPayeeName`: the server creates the payee in the same write. */
  input: TxnInput
}

/**
 * Every register and balance can change with a write: a transfer changes another account too. The
 * register reads afresh in place, keeping the rows loaded.
 */
function refresh(client: QueryClient) {
  void client.invalidateQueries({ queryKey: ['register'] })
  void client.invalidateQueries({ queryKey: ['accounts'] })
  void client.invalidateQueries({ queryKey: ['account'] })
  void client.invalidateQueries({ queryKey: ['bills'] })
  void client.invalidateQueries({ queryKey: ['forecast'] })
  // A transaction changed can be on a statement being reconciled.
  void client.invalidateQueries({ queryKey: ['statement'] })
  void client.invalidateQueries({ queryKey: ['statements'] })
}

/**
 * Reads every register and balance afresh, as after a write. Given a transaction, also forgets its
 * cached read, so an editor opened on it next waits for a fresh one.
 */
export function useRefresh(): (txnUid?: string) => void {
  const client = useQueryClient()
  return (txnUid) => {
    if (txnUid) client.removeQueries({ queryKey: ['transaction', txnUid] })
    refresh(client)
  }
}

/** Whether a write was refused because the transaction changed after it was read. */
export function isStale(err: unknown): boolean {
  return err instanceof ApiError && err.code === 'STALE'
}

/** Whether an amount was refused because its account's currency changed after the entry was started. */
export function isCurrencyChanged(err: unknown): boolean {
  return err instanceof ApiError && err.code === 'ACCOUNT_CURRENCY_CHANGED'
}

/**
 * Whether a new transaction was refused because its uid is taken: an earlier save of the same entry
 * may have been made after all (its answer lost) and the entry changed since, or that transaction
 * was deleted. The register is read again so the user can see it.
 */
export function isUidInUse(err: unknown): boolean {
  return err instanceof ApiError && err.code === 'UID_IN_USE'
}

/**
 * Creates or replaces a transaction in the account; a new payee is created by the same write. A new
 * transaction carries the uid its draft was made with (`input.uid`), so sending it again after a
 * lost answer makes nothing new.
 */
export function useSaveTxn(accountUid: string) {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({ uid, version, confirmReconciled, input }: Save): Promise<TxnDetail> => {
      const body = input
      if (uid && version === undefined) throw new ApiError('UNKNOWN')
      const { data, error } = uid
        ? await api.PUT('/api/transactions/{uid}', {
            params: { path: { uid }, query: { version: version as number, confirmReconciled } },
            body,
          })
        : await api.POST('/api/accounts/{uid}/transactions', {
            params: { path: { uid: accountUid } },
            body,
          })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: (_, { input }) => {
      if (input.newPayeeName) void client.invalidateQueries({ queryKey: ['payees'] })
      refresh(client)
    },
    onError: (err, { input }) => {
      // The page still shows the currency the amount was refused in.
      if (isCurrencyChanged(err)) refresh(client)
      if (!isUidInUse(err)) return
      // The earlier save may have made the transaction (and its new payee): show it.
      if (input.newPayeeName) void client.invalidateQueries({ queryKey: ['payees'] })
      refresh(client)
    },
  })
}

/** A transaction to delete, at the version read: the server refuses a stale one (`STALE`). */
export interface Deletion {
  uid: string
  version: number
  /** As for a save. */
  confirmReconciled?: number
}

/** Deletes a transaction (and the other side of each of its transfers). */
export function useDeleteTxn() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({ uid, version, confirmReconciled }: Deletion) => {
      const { error, response } = await api.DELETE('/api/transactions/{uid}', {
        params: { path: { uid }, query: { version, confirmReconciled } },
      })
      if (error || !response.ok) throw apiError(error)
    },
    onSuccess: () => refresh(client),
  })
}
