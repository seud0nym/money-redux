import type { TFunction } from 'i18next'
import type { components } from '../api/schema'

type Account = components['schemas']['AccountSummary']
type Group = components['schemas']['AccountGroupItem']

export interface Section {
  key: string
  title: string
  accounts: Account[]
}

/**
 * The accounts under the book's groups, in the groups' order; accounts with no group sit under a
 * heading for their kind. Sections with no account are left out.
 */
export function accountSections(groups: Group[], accounts: Account[], t: TFunction): Section[] {
  const sections: Section[] = groups.map((g) => ({
    key: g.uid ?? '',
    title: g.name ?? '',
    accounts: accounts.filter((a) => a.groupUid === g.uid),
  }))
  const known = new Set(groups.map((g) => g.uid))
  const ungrouped = accounts.filter((a) => !a.groupUid || !known.has(a.groupUid))
  for (const kind of new Set(ungrouped.map((a) => a.kind ?? ''))) {
    sections.push({
      key: `kind:${kind}`,
      title: t(`accounts.kind.${kind}`, { defaultValue: kind }),
      accounts: ungrouped.filter((a) => (a.kind ?? '') === kind),
    })
  }
  return sections.filter((s) => s.accounts.length > 0)
}
