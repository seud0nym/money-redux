import type { components } from '../api/schema'

/** A Home panel as the user arranged it. The list's order is the order of the panels. */
export type HomePanel = components['schemas']['HomePanel']

/**
 * The kept arrangement as this page shows it: a kept panel the page no longer has is left out, and
 * one not kept is added at the end, open and shown.
 */
export function arrange(stored: HomePanel[], known: string[]): HomePanel[] {
  const kept = stored.filter((p) => known.includes(p.id))
  const added = known
    .filter((id) => !kept.some((p) => p.id === id))
    .map((id) => ({ id, collapsed: false, hidden: false }))
  return [...kept, ...added]
}

/** The list with the panel one place earlier or later; the same list if it is already at that end. */
export function move(list: HomePanel[], id: string, by: -1 | 1): HomePanel[] {
  const from = list.findIndex((p) => p.id === id)
  const to = from + by
  if (from < 0 || to < 0 || to >= list.length) return list
  const next = [...list]
  ;[next[from], next[to]] = [next[to], next[from]]
  return next
}
