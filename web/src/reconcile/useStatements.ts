import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import type { QueryClient } from '@tanstack/react-query'
import { holdsInexact } from '../api/exact'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import { useRefresh } from '../register/useEntry'
import type {
  StatementAutoBalance,
  StatementDetail,
  StatementInput,
  StatementList,
} from './statement'

export const listKey = (accountUid: string) => ['statements', accountUid]
export const detailKey = (uid: string) => ['statement', uid]

/** An account's statements and the opening balance to offer for the next. */
export function useStatementList(accountUid: string) {
  return useQuery({
    gcTime: 0,
    queryKey: listKey(accountUid),
    queryFn: async ({ signal }): Promise<StatementList> => {
      const { data, error } = await api.GET('/api/accounts/{uid}/statements', {
        params: { path: { uid: accountUid } },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data
    },
  })
}

/** One statement with its transactions; nothing is read without a uid. */
export function useStatement(uid: string | null | undefined) {
  return useQuery({
    enabled: !!uid,
    gcTime: 0,
    retry: false,
    queryKey: detailKey(uid ?? ''),
    queryFn: async ({ signal }): Promise<StatementDetail> => {
      const { data, error } = await api.GET('/api/statements/{uid}', {
        params: { path: { uid: uid as string } },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data
    },
  })
}

/** After a write refused: it may be out of date, so the next try is made from a fresh read. */
function reread(client: QueryClient, accountUid: string, uid: string) {
  void client.invalidateQueries({ queryKey: detailKey(uid) })
  void client.invalidateQueries({ queryKey: listKey(accountUid) })
}

/** Puts a statement a write answered with in place of any read of it still under way. */
async function keep(client: QueryClient, detail: StatementDetail) {
  const key = detailKey(detail.statement?.uid ?? '')
  await client.cancelQueries({ queryKey: key })
  // With an amount not read exactly, it is read again instead, which says so.
  if (holdsInexact(detail)) void client.invalidateQueries({ queryKey: key })
  else client.setQueryData(key, detail)
}

/** Starts a statement, or replaces an unfinished one's details at the version read. */
export function useSaveStatement(accountUid: string) {
  const client = useQueryClient()
  const refresh = useRefresh()
  return useMutation({
    mutationFn: async (save: {
      uid?: string
      version?: number
      input: StatementInput
    }): Promise<StatementDetail> => {
      const { data, error } = save.uid
        ? await api.PUT('/api/statements/{uid}', {
            params: { path: { uid: save.uid }, query: { version: save.version as number } },
            body: save.input,
          })
        : await api.POST('/api/accounts/{uid}/statements', {
            params: { path: { uid: accountUid } },
            body: save.input,
          })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: async (detail) => {
      await keep(client, detail)
      // The list is read before the caller moves on, so it names the statement as unfinished.
      await client.invalidateQueries({ queryKey: listKey(accountUid) })
      // Fees and interest are transactions.
      refresh()
    },
  })
}

/** Finishes a statement, or enters its adjustment, at the version read. */
export function useStatementAction(accountUid: string) {
  const client = useQueryClient()
  const refresh = useRefresh()
  return useMutation({
    mutationFn: async (
      action: { uid: string; version: number } & (
        { type: 'finish' } | { type: 'adjust'; categoryUid: string }
      ),
    ): Promise<StatementDetail> => {
      const params = { path: { uid: action.uid }, query: { version: action.version } }
      const { data, error } =
        action.type === 'finish'
          ? await api.POST('/api/statements/{uid}/finish', { params })
          : await api.POST('/api/statements/{uid}/adjustment', {
              params,
              body: { categoryUid: action.categoryUid },
            })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: async (detail) => {
      await keep(client, detail)
      await client.invalidateQueries({ queryKey: listKey(accountUid) })
      refresh()
    },
    onError: (_, { uid }) => reread(client, accountUid, uid),
  })
}

/** Asks which transactions are on the statement, at the version read; one answer is ticked. */
export function useAutoBalance(accountUid: string) {
  const client = useQueryClient()
  const refresh = useRefresh()
  return useMutation({
    mutationFn: async (ask: { uid: string; version: number }): Promise<StatementAutoBalance> => {
      const { data, error } = await api.POST('/api/statements/{uid}/auto-balance', {
        params: { path: { uid: ask.uid }, query: { version: ask.version } },
      })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: async (result) => {
      await keep(client, result.detail!)
      await client.invalidateQueries({ queryKey: listKey(accountUid) })
      // Ticking changes what is cleared.
      refresh()
    },
    onError: (_, { uid }) => reread(client, accountUid, uid),
  })
}

/** Discards an unfinished statement, or undoes the latest finished one. */
export function useRemoveStatement(accountUid: string) {
  const client = useQueryClient()
  const refresh = useRefresh()
  return useMutation({
    mutationFn: async (remove: {
      uid: string
      version: number
      confirmReconciled?: number
    }): Promise<void> => {
      const { error, response } = await api.DELETE('/api/statements/{uid}', {
        params: {
          path: { uid: remove.uid },
          query: { version: remove.version, confirmReconciled: remove.confirmReconciled },
        },
      })
      if (error || !response.ok) throw apiError(error)
    },
    onSuccess: async () => {
      await client.invalidateQueries({ queryKey: listKey(accountUid) })
      refresh()
    },
    onError: (_, { uid }) => reread(client, accountUid, uid),
  })
}
