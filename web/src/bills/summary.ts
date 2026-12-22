import type { TFunction } from 'i18next'
import { LAST_DAY } from './scheduleDraft'
import type { Frequency } from './scheduleDraft'

export interface Rule {
  frequency: Frequency
  intervalCount: number
  monthDay?: number
  monthDay2?: number
  startOn: string
  /** The first coming date, if known: a weekly rule's weekday, a yearly rule's month. */
  firstOn?: string
  endOn?: string
  maxOccurrences?: number
}

function utc(iso: string): Date {
  const [y, m, d] = iso.split('-').map(Number)
  return new Date(Date.UTC(y, m - 1, d))
}

/** The rule in words, such as "Every 2 weeks on Tuesday". Dates and weekdays come from `Intl`. */
export function ruleSummary(t: TFunction, rule: Rule, locale?: string): string {
  const format = (iso: string, options: Intl.DateTimeFormatOptions) =>
    new Intl.DateTimeFormat(locale, { ...options, timeZone: 'UTC' }).format(utc(iso))
  const day = (n: number) =>
    n === LAST_DAY ? t('bills.summary.lastDay') : t('bills.summary.day', { day: n })
  const { frequency, intervalCount: count, startOn } = rule
  const first = rule.firstOn ?? startOn
  const startDay = utc(startOn).getUTCDate()
  const text = () => {
    switch (frequency) {
      case 'once':
        return t('bills.summary.once', { date: format(first, { dateStyle: 'long' }) })
      case 'daily':
        return t('bills.summary.daily', { count })
      case 'weekly':
        return t('bills.summary.weekly', { count, weekday: format(first, { weekday: 'long' }) })
      case 'semi_monthly':
        // Without both days the server derives them from the start; the dates below show them.
        return rule.monthDay !== undefined && rule.monthDay2 !== undefined
          ? t('bills.summary.semiMonthlyDays', {
              count,
              first: day(rule.monthDay),
              second: day(rule.monthDay2),
            })
          : t('bills.summary.semiMonthly', { count })
      case 'monthly':
        return t('bills.summary.monthly', { count, day: day(rule.monthDay ?? startDay) })
      case 'yearly': {
        const month = format(first, { month: 'long' })
        return t('bills.summary.yearly', { count, month, day: day(rule.monthDay ?? startDay) })
      }
    }
  }
  const parts = [text()]
  if (frequency !== 'once' && rule.endOn) {
    parts.push(t('bills.summary.until', { date: format(rule.endOn, { dateStyle: 'long' }) }))
  }
  if (frequency !== 'once' && rule.maxOccurrences !== undefined) {
    parts.push(t('bills.summary.times', { count: rule.maxOccurrences }))
  }
  return parts.join(t('bills.summary.join'))
}
