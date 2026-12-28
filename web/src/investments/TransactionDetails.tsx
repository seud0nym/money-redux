import { Paper, Title } from '@mantine/core'
import { useId } from 'react'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { Amount } from '../app/Amount'
import type { MinorUnits } from '../lib/currency'
import { formatDate } from '../lib/date'
import classes from './TransactionDetails.module.css'
import { SplitMark, activityName, priceText, quantityText } from './txnText'
import type { InvestmentTxn } from './useInvestmentTxns'

/** Activities whose cash, or shares, come from the other account; the rest send theirs to it. */
const FROM = new Set(['buy', 'cover_short', 'other_expense', 'transfer_in', 'transfer_in_short'])

/** One investment transaction, read only. A field stays when it is blank, so the list above keeps its height. */
export function TransactionDetails({
  row: r,
  currency,
  units,
  locale,
}: {
  row: InvestmentTxn
  currency: string
  units: MinorUnits
  locale?: string
}) {
  const { t } = useTranslation()
  const titleId = useId()
  const money = (cents: number | null | undefined) =>
    cents == null ? null : (
      <Amount cents={cents} currency={currency} units={units} locale={locale} />
    )
  const state = r.voided ? 'void' : r.clearedState
  const column = (id: string) => t(`investments.txns.column.${id}`)
  const words: [string, ReactNode][] = [
    [column('date'), formatDate(r.postedOn ?? '', locale)],
    [column('investment'), r.securityName],
    [column('activity'), activityName(t, r.activity)],
    [
      t(FROM.has(r.activity ?? '') ? 'investments.txns.from' : 'investments.txns.to'),
      (r.cash ?? r.transfer)?.accountName,
    ],
    [t('investments.txns.memo'), r.memo],
  ]
  const figures: [string, ReactNode][] = [
    [
      column('quantity'),
      <>
        {quantityText(r, locale)}
        {r.splitAdjusted && r.quantityE8 != null && <SplitMark />}
      </>,
    ],
    [
      column('price'),
      <>
        {priceText(r, locale)}
        {r.splitAdjusted && r.priceE10 != null && <SplitMark />}
      </>,
    ],
    [t('investments.txns.commission'), money(r.commissionCents)],
    [column('total'), money(r.totalCents)],
    [
      t('investments.txns.state'),
      state === 'uncleared'
        ? t('investments.txns.uncleared')
        : t(`register.state.${state}.name`, { defaultValue: state }),
    ],
  ]
  return (
    <Paper withBorder p="xs" component="section" aria-labelledby={titleId}>
      <Title order={2} size="h5" id={titleId}>
        {t('register.entry.viewTitle')}
      </Title>
      <div className={classes.columns}>
        {[words, figures].map((fields, i) => (
          <dl key={i} className={classes.fields}>
            {fields.map(([label, value]) => (
              <div key={label} className={classes.field}>
                <dt>{label}</dt>
                <dd>{value}</dd>
              </div>
            ))}
          </dl>
        ))}
      </div>
    </Paper>
  )
}
