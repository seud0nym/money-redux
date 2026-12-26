import { useState } from 'react'
import { bookKey } from '../api/whichBook'

/**
 * What is collapsed on a list page: the ids of its groups. Anything else is shown open. Kept for
 * each book apart.
 */
export function useCollapsed(name: string) {
  const [key] = useState(() => bookKey(name))
  const [read] = useState(() => readIds(key))
  const [ids, setIds] = useState(read.ids)
  const [notKept, setNotKept] = useState(read.failed)

  function keep(next: string[]) {
    setIds(next)
    try {
      localStorage.setItem(key, JSON.stringify(next))
    } catch {
      setNotKept(true)
    }
  }

  return {
    isCollapsed: (id: string) => ids.includes(id),
    toggle: (id: string) =>
      keep(ids.includes(id) ? ids.filter((other) => other !== id) : [...ids, id]),
    /** Adds to what is already collapsed, so that a group not listed just now keeps its choice. */
    collapseAll: (all: string[]) => keep([...new Set([...ids, ...all])]),
    expandAll: () => keep([]),
    /** True when the browser would not keep or return the choice. */
    notKept,
  }
}

function readIds(key: string): { ids: string[]; failed: boolean } {
  try {
    const raw = localStorage.getItem(key)
    if (raw === null) return { ids: [], failed: false }
    const ids: unknown = JSON.parse(raw)
    if (Array.isArray(ids) && ids.every((id) => typeof id === 'string'))
      return { ids, failed: false }
  } catch {
    // Reported below: the stored choice could not be read.
  }
  return { ids: [], failed: true }
}
