import type { TFunction } from 'i18next'
import { useTranslation } from 'react-i18next'
import { formatScaled } from '../lib/scaled'
import type { InvestmentTxn } from './useInvestmentTxns'

/** An activity's name, or as the server sent it if this build does not know it. */
export function activityName(t: TFunction, activity = ''): string {
  return t(`investments.activity.${activity}`, { defaultValue: activity })
}

/** A quantity, blank where the activity has none. */
export function quantityText(row: InvestmentTxn, locale?: string): string {
  return row.quantityE8 == null ? '' : formatScaled(row.quantityE8, 8, locale)
}

/** A price, blank where the activity has none. */
export function priceText(row: InvestmentTxn, locale?: string): string {
  return row.priceE10 == null ? '' : formatScaled(row.priceE10, 10, locale, 2, 10)
}

/** Marks a figure put in the units after a stock split; the words under the list say so. */
export function SplitMark() {
  const { t } = useTranslation()
  return (
    <abbr title={t('investments.txns.splitMeaning')} style={{ textDecoration: 'none' }}>
      {t('investments.txns.splitMark')}
    </abbr>
  )
}
