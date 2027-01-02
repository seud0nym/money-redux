import { useQueryClient } from '@tanstack/react-query'
import { useRef, useState } from 'react'
import { holdsInexact } from '../api/exact'
import { api } from '../api/client'
import { apiError } from '../api/errors'
import { withTicks } from './statement'
import type { StatementDetail } from './statement'
import { detailKey, listKey } from './useStatements'

/** The most transactions the server takes in one request's list. */
const MAX_TICKS = 10_000

/**
 * Ticks and unticks. Each request takes the statement's version from the last answer, so one is
 * sent at a time: clicks made meanwhile wait, and go together in the next.
 */
export function useTicks(accountUid: string, uid: string) {
  const client = useQueryClient()
  // Wanted and not yet sent, and whether a request is under way.
  const queue = useRef(new Map<string, boolean>())
  const sending = useRef(false)
  // The version last answered: leaving the screen drops the read, and ticks still waiting are sent.
  const answered = useRef(0)
  // What is asked for and not yet answered: shown at once.
  const [pending, setPending] = useState<ReadonlyMap<string, boolean>>(new Map())
  const [error, setError] = useState<unknown>()

  async function flush() {
    if (sending.current) return
    sending.current = true
    const key = detailKey(uid)
    try {
      while (queue.current.size > 0) {
        const batch = new Map([...queue.current].slice(0, MAX_TICKS))
        for (const txnUid of batch.keys()) queue.current.delete(txnUid)
        const detail = client.getQueryData<StatementDetail>(key)
        const uids = (ticked: boolean) => [...batch].filter(([, v]) => v === ticked).map(([k]) => k)
        const { data, error } = await api.POST('/api/statements/{uid}/ticks', {
          params: {
            path: { uid },
            query: { version: detail?.statement?.version ?? answered.current },
          },
          body: { tick: uids(true), untick: uids(false) },
        })
        if (error || !data) throw apiError(error)
        answered.current = data.statement?.version ?? 0
        await client.cancelQueries({ queryKey: key })
        // With an amount not read exactly, the read below says so.
        if (!holdsInexact(data)) {
          client.setQueryData<StatementDetail>(key, (d) => d && withTicks(d, data))
        }
        setPending(new Map(queue.current))
      }
    } catch (err) {
      // What was asked for no longer fits what is on the server: show that instead.
      queue.current.clear()
      setError(err)
      void client.invalidateQueries({ queryKey: key })
    } finally {
      sending.current = false
      setPending(new Map(queue.current))
      // The statement too: a screen opened again while these were sent reads what they made.
      for (const k of [['register'], ['accounts'], ['account'], listKey(accountUid), key]) {
        void client.invalidateQueries({ queryKey: k })
      }
    }
  }

  function setTicks(wanted: ReadonlyMap<string, boolean>) {
    if (wanted.size === 0) return
    setError(undefined)
    for (const [txnUid, ticked] of wanted) queue.current.set(txnUid, ticked)
    setPending((p) => new Map([...p, ...wanted]))
    void flush()
  }

  const setTick = (txnUid: string, ticked: boolean) => setTicks(new Map([[txnUid, ticked]]))

  return { pending, error, setTick, setTicks }
}
