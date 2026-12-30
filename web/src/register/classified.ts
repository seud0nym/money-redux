import { ApiError } from '../api/errors'
import type { components } from '../api/schema'

export type ClassificationItem = components['schemas']['ClassificationItem']
export type ClassificationValueItem = components['schemas']['ClassificationValueItem']
type Assigned = components['schemas']['AssignedClassification']
type AssignedInput = components['schemas']['AssignedClassificationInput']

/** A value field as typed. The value is chosen only while `text` still reads its label. */
export interface ClassValue {
  uid?: string
  label: string
  text: string
}

/**
 * The values of a transaction or one of its lines, by classification uid. Undefined where nothing
 * was ever read or typed: a save then says nothing of them, so the server keeps what it has. An
 * empty one removes them all.
 */
export type Classified = Record<string, ClassValue>

export function hasValues(c: Classified | undefined): boolean {
  return c !== undefined && Object.keys(c).length > 0
}

/** The values read with a transaction or line; undefined when it has none. */
export function classifiedFrom(
  assigned: Assigned[] | undefined,
  pathSeparator: string,
): Classified | undefined {
  const out: Classified = {}
  for (const a of assigned ?? []) {
    if (!a.classificationUid || !a.valueUid) continue
    const label = (a.valuePath ?? []).join(pathSeparator)
    out[a.classificationUid] = { uid: a.valueUid, label, text: label }
  }
  return hasValues(out) ? sorted(out) : undefined
}

/** In a fixed order, so that drafts with the same values compare as the same. */
function sorted(c: Classified): Classified {
  return Object.fromEntries(Object.entries(c).sort(([a], [b]) => a.localeCompare(b)))
}

/** With the classification's value set, or removed when `value` is undefined. */
export function withValue(
  c: Classified | undefined,
  classificationUid: string,
  value: ClassValue | undefined,
): Classified {
  const out = { ...c }
  if (value) out[classificationUid] = value
  else delete out[classificationUid]
  return sorted(out)
}

/** `over`'s values in place of `under`'s, per classification. */
export function overlaid(
  under: Classified | undefined,
  over: Classified | undefined,
): Classified | undefined {
  return under || over ? sorted({ ...under, ...over }) : undefined
}

/** The values as a save sends them; undefined to say nothing. Throws for one not chosen. */
export function toAssigned(c: Classified | undefined, field: string): AssignedInput[] | undefined {
  if (!c) return undefined
  return Object.entries(c).map(([classificationUid, v]) => {
    if (!v.uid || v.text !== v.label) throw new ApiError('VALUE_UNKNOWN', { field })
    return { classificationUid, valueUid: v.uid }
  })
}
