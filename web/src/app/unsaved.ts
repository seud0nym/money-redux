import { useEffect, useState } from 'react'

/** A mark for each form on the page that holds something typed and not saved. */
const unsaved = new Set<object>()

/** Marks the page as holding something not saved, for as long as `changed` is true and the form is there. */
export function useUnsaved(changed: boolean) {
  useEffect(() => {
    if (!changed) return
    const mark = {}
    unsaved.add(mark)
    return () => {
      unsaved.delete(mark)
    }
  }, [changed])
}

/** {@link useUnsaved} for a form whose draft is plain data: changed once it differs from the first one. */
export function useUnsavedDraft(draft: unknown) {
  const now = JSON.stringify(draft)
  const [start] = useState(now)
  useUnsaved(now !== start)
}

export function hasUnsaved(): boolean {
  return unsaved.size > 0
}
