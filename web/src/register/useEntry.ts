import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import type { QueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { ApiError, apiError } from '../api/errors'
import type { components } from '../api/schema'
import type { EntryContext } from './draft'
import { markedInput } from './mark'
import type { Mark } from './mark'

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

/**
 * The accounts an account has transferred money to, the latest first. Under the account's own key,
 * so that a save reads it again.
 */
export function useTransferTargets(accountUid: string, enabled: boolean) {
  return useQuery({
    queryKey: ['account', accountUid, 'transferTargets'],
    enabled,
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/accounts/{uid}/transfer-targets', {
        params: { path: { uid: accountUid } },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data.accountUids ?? []
    },
  })
}

/** The book's classifications, each with its values that are not hidden. */
export function useClassifications() {
  return useQuery({
    queryKey: ['classifications'],
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/classifications', { signal })
      if (error || !data) throw apiError(error)
      return data.classifications ?? []
    },
  })
}

/** Creates a value of a classification. */
export function useCreateValue() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({
      classificationUid,
      ...body
    }: components['schemas']['NewClassificationValue'] & { classificationUid: string }) => {
      const { data, error } = await api.POST('/api/classifications/{uid}/values', {
        params: { path: { uid: classificationUid } },
        body,
      })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: () => void client.invalidateQueries({ queryKey: ['classifications'] }),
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

async function readTxn(uid: string, signal?: AbortSignal): Promise<TxnDetail> {
  const { data, error } = await api.GET('/api/transactions/{uid}', {
    params: { path: { uid } },
    signal,
  })
  if (error || !data) throw apiError(error)
  return data
}

/** One transaction with its lines, for editing. Read afresh each time an editor opens. */
export function useTxn(uid: string) {
  return useQuery({
    queryKey: ['transaction', uid],
    queryFn: ({ signal }) => readTxn(uid, signal),
    gcTime: 0,
    staleTime: 0,
    retry: false,
  })
}

/**
 * A transaction shown, not edited, for what its register row does not hold. The row's version is
 * part of the key, so a changed row is read again. Apart from {@link useTxn}'s read, as
 * {@link useTxnPlace} is.
 */
export function useShownTxn(uid: string, version: number, enabled: boolean) {
  return useQuery({
    queryKey: ['transactionShown', uid, version],
    queryFn: ({ signal }) => readTxn(uid, signal),
    enabled,
    gcTime: 0,
    staleTime: Infinity,
  })
}

/**
 * Where a transaction is: its account and date, and its kind. Apart from {@link useTxn}'s read, which an editor opened
 * later would otherwise find already made, and out of date.
 */
export function useTxnPlace(uid: string) {
  return useQuery({
    queryKey: ['transactionPlace', uid],
    queryFn: async ({ signal }) => {
      const { accountUid, postedOn, kind } = await readTxn(uid, signal)
      return { accountUid, postedOn, kind }
    },
    gcTime: 0,
    staleTime: Infinity,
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

/** Whether a transaction could not be read because there is none with its uid. */
export function isNotFound(err: unknown): boolean {
  return err instanceof ApiError && err.code === 'NOT_FOUND'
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

async function replaceTxn(
  uid: string,
  version: number,
  body: TxnInput,
  confirmReconciled: number | undefined,
): Promise<TxnDetail> {
  const { data, error } = await api.PUT('/api/transactions/{uid}', {
    params: { path: { uid }, query: { version, confirmReconciled } },
    body,
  })
  if (error || !data) throw apiError(error)
  return data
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
      if (uid && version === undefined) throw new ApiError('UNKNOWN')
      if (uid) return replaceTxn(uid, version as number, input, confirmReconciled)
      const { data, error } = await api.POST('/api/accounts/{uid}/transactions', {
        params: { path: { uid: accountUid } },
        body: input,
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

/** A transaction to mark, at the version of the row shown: a stale one is refused (`STALE`). */
export interface Marking {
  uid: string
  version: number
  mark: Mark
  ctx: EntryContext
  /** As for a save. */
  confirmReconciled?: number
}

/** Marks a transaction, which is read first: a write replaces all of it, and a row holds only a part. */
export function useMarkTxn() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({ uid, version, mark, ctx, confirmReconciled }: Marking) =>
      replaceTxn(uid, version, markedInput(await readTxn(uid), mark, ctx), confirmReconciled),
    onSuccess: () => refresh(client),
  })
}

/** A transaction to move to another account, at the version of the row shown. */
export interface Move {
  uid: string
  version: number
  accountUid: string
  /** As for a save. */
  confirmReconciled?: number
}

/** Moves a transaction to another account. */
export function useMoveTxn() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({ uid, version, accountUid, confirmReconciled }: Move) => {
      const { data, error } = await api.POST('/api/transactions/{uid}/move', {
        params: { path: { uid }, query: { version, confirmReconciled } },
        body: { accountUid },
      })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: () => refresh(client),
  })
}

/** Creates a copy of a transaction in an account: `input.uid` as for a save. */
export function useCopyTxn() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({ accountUid, input }: { accountUid: string; input: TxnInput }) => {
      const { data, error } = await api.POST('/api/accounts/{uid}/transactions', {
        // The server then holds the copy to the accounts a move may go to.
        params: { path: { uid: accountUid }, query: { copy: true } },
        body: input,
      })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: () => refresh(client),
    onError: (err) => {
      // The earlier save may have made it.
      // Or the account is not what the list offering it showed.
      const refused = err instanceof ApiError && err.code.startsWith('TXN_COPY_')
      if (refused || isCurrencyChanged(err) || isUidInUse(err)) refresh(client)
    },
  })
}
