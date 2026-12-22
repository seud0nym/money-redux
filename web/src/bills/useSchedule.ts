import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import type { QueryClient } from '@tanstack/react-query'
import { api } from '../api/client'
import { ApiError, apiError } from '../api/errors'
import type { components } from '../api/schema'
import { isCurrencyChanged } from '../register/useEntry'

export type ScheduleDetail = components['schemas']['ScheduleDetail']
export type ScheduleInput = components['schemas']['ScheduleInput']

/** What the preview of a rule's coming dates asks for. */
export interface DatesQuery {
  frequency: string
  intervalCount: number
  monthDay?: number
  monthDay2?: number
  startOn: string
  /** The first date, when the schedule keeps a stored one. */
  nextDueOn?: string
  /** Otherwise the rule's first date on or after this one (default `startOn`). */
  from?: string
  count: number
}

/** The coming dates of a rule, as the server works them out. No request while `query` is null. */
export function useScheduleDates(query: DatesQuery | null) {
  return useQuery({
    queryKey: ['schedule-dates', query],
    enabled: query !== null,
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/schedule-dates', {
        params: { query: query as DatesQuery },
        signal,
      })
      if (error || !data) throw apiError(error)
      return data.dates ?? []
    },
  })
}

/** One schedule, read afresh each time an editor opens. */
export function useSchedule(uid: string | undefined) {
  return useQuery({
    queryKey: ['schedule', uid],
    enabled: uid !== undefined,
    queryFn: async ({ signal }) => {
      const { data, error } = await api.GET('/api/schedules/{uid}', {
        params: { path: { uid: uid as string } },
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

/** Whether a write was refused because the schedule changed after it was read. */
export function isStaleSchedule(err: unknown): boolean {
  return err instanceof ApiError && err.code === 'STALE'
}

/** A schedule write moves bills and forecasts; nothing posts until a bill is entered. */
function refresh(client: QueryClient) {
  void client.invalidateQueries({ queryKey: ['bills'] })
  void client.invalidateQueries({ queryKey: ['forecast'] })
  // A bill fixes its accounts' currency (`currencyLocked`).
  void client.invalidateQueries({ queryKey: ['account'] })
}

/** Creates a schedule, or replaces one at the version read. */
export function useSaveSchedule() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({
      uid,
      version,
      input,
    }: {
      uid?: string
      version?: number
      input: ScheduleInput
    }) => {
      const { data, error } = uid
        ? await api.PUT('/api/schedules/{uid}', {
            params: { path: { uid }, query: { version: version as number } },
            body: input,
          })
        : await api.POST('/api/schedules', { body: input })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: () => refresh(client),
    // The form still shows the currency the amount was refused in.
    onError: (err) => {
      if (isCurrencyChanged(err)) void client.invalidateQueries({ queryKey: ['accounts'] })
    },
  })
}

/** Ends a schedule: no more occurrences, kept for history. */
export function useEndSchedule() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({ uid, version }: { uid: string; version: number }) => {
      const { data, error } = await api.POST('/api/schedules/{uid}/end', {
        params: { path: { uid }, query: { version } },
      })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: () => refresh(client),
  })
}

/** What happens to one occurrence: changed (date, amount or both), or the change undone. */
export interface OccurrenceWrite {
  uid: string
  version: number
  occurrenceOn: string
  /** Null removes the change made. */
  change: { movedToOn: string | null; amountCents: number | null } | null
}

export function useChangeOccurrence() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async ({ uid, version, occurrenceOn, change }: OccurrenceWrite) => {
      const params = { path: { uid, occurrenceOn }, query: { version } }
      const { data, error } = change
        ? await api.PUT('/api/schedules/{uid}/exceptions/{occurrenceOn}', {
            params,
            body: { action: 'change', ...change },
          })
        : await api.DELETE('/api/schedules/{uid}/exceptions/{occurrenceOn}', { params })
      if (error || !data) throw apiError(error)
      return data
    },
    onSettled: () => refresh(client),
  })
}

/** Creates a payee for a name typed that matches none, and returns its uid. */
export function useCreatePayee() {
  const client = useQueryClient()
  return useMutation({
    mutationFn: async (name: string) => {
      const { data, error } = await api.POST('/api/payees', { body: { name } })
      if (error || !data) throw apiError(error)
      return data
    },
    onSuccess: () => void client.invalidateQueries({ queryKey: ['payees'] }),
  })
}
