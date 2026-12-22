const KEY = 'money-redux.home.panels'

/** The ids of the panels the user collapsed or hid. Any other panel is shown open. */
export interface PanelChoice {
  collapsed: string[]
  hidden: string[]
}

export interface PanelChoiceRead {
  choice: PanelChoice
  /** True when something was stored but could not be read, so everything is shown open. */
  failed: boolean
}

const everythingOpen = (): PanelChoice => ({ collapsed: [], hidden: [] })

const ids = (value: unknown): value is string[] =>
  Array.isArray(value) && value.every((v) => typeof v === 'string')

/** The panel choice kept in this browser's storage. A missing one is everything open. */
export function readPanelChoice(storage?: Pick<Storage, 'getItem'>): PanelChoiceRead {
  try {
    const raw = (storage ?? localStorage).getItem(KEY)
    if (raw === null) return { choice: everythingOpen(), failed: false }
    const { collapsed, hidden } = JSON.parse(raw) as Partial<PanelChoice>
    if (ids(collapsed) && ids(hidden)) return { choice: { collapsed, hidden }, failed: false }
  } catch {
    // Reported below: the stored choice could not be read.
  }
  return { choice: everythingOpen(), failed: true }
}

/** Remembers the choice. Returns false when the browser would not keep it. */
export function savePanelChoice(choice: PanelChoice, storage?: Pick<Storage, 'setItem'>): boolean {
  try {
    ;(storage ?? localStorage).setItem(KEY, JSON.stringify(choice))
    return true
  } catch {
    return false
  }
}
