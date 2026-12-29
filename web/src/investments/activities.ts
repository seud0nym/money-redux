/** A figure of an investment transaction. */
export type Figure = 'quantity' | 'price' | 'commission' | 'total'

const TRADE = ['quantity', 'price', 'commission', 'total'] as const
const COSTED = ['quantity', 'price', 'total'] as const
const UNITS = ['quantity'] as const
const TOTAL = ['total'] as const

/** What an activity has; as `InvestmentActivity` in the server, which checks it. */
export interface Activity {
  figures: readonly Figure[]
  /** Which way it goes to another account, where it does: its cash, or the shares themselves. */
  other?: 'from' | 'to'
  /** Whether it is its cash that does. */
  cash: boolean
  needsSecurity: boolean
  /** Whether it can be entered, changed and deleted; the others only come from Money. */
  entered: boolean
}

type Rest = Partial<Pick<Activity, 'cash' | 'needsSecurity' | 'entered'>>

function activity(figures: readonly Figure[], other?: 'from' | 'to', rest: Rest = {}): Activity {
  return {
    figures,
    other,
    cash: other !== undefined,
    needsSecurity: figures !== TOTAL,
    entered: true,
    ...rest,
  }
}

const READ_ONLY = { entered: false }
const SHARES = { cash: false, entered: false }

const ACTIVITIES: Record<string, Activity> = {
  buy: activity(TRADE, 'from'),
  sell: activity(TRADE, 'to'),
  dividend: activity(TOTAL, 'to'),
  interest: activity(TOTAL, 'to'),
  other_income: activity(TOTAL, 'to'),
  other_expense: activity(TOTAL, 'from'),
  return_of_capital: activity(TOTAL, 'to', { needsSecurity: true }),
  reinvest_dividend: activity(TRADE),
  reinvest_interest: activity(TRADE),
  add_shares: activity(COSTED),
  remove_shares: activity(UNITS),
  cap_gain_untaxed: activity(TOTAL, 'to'),
  cap_gain_tapered: activity(TOTAL, 'to'),
  cap_gain_taxed: activity(TOTAL, 'to'),
  reinvest_cap_gain_untaxed: activity(TRADE),
  reinvest_cap_gain_tapered: activity(TRADE),
  reinvest_cap_gain_taxed: activity(TRADE),
  short_sell: activity(TRADE, 'to', READ_ONLY),
  cover_short: activity(TRADE, 'from', READ_ONLY),
  transfer_in: activity(UNITS, 'from', SHARES),
  transfer_out: activity(UNITS, 'to', SHARES),
  transfer_in_short: activity(UNITS, 'from', SHARES),
  transfer_out_short: activity(UNITS, 'to', SHARES),
}

/** One this build does not know is shown with every figure, and cannot be changed. */
const UNKNOWN = activity(TRADE, 'to', SHARES)

export function activityOf(code: string): Activity {
  return Object.hasOwn(ACTIVITIES, code) ? ACTIVITIES[code] : UNKNOWN
}

/** The activities that can be entered, in the order they are offered. */
export const ENTERED: readonly string[] = Object.keys(ACTIVITIES).filter(
  (code) => ACTIVITIES[code].entered,
)
