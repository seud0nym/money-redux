import { Text } from '@mantine/core'
import { useMediaQuery } from '@mantine/hooks'
import { createColumnHelper } from '@tanstack/react-table'
import { useMemo, useState } from 'react'
import { Trans, useTranslation } from 'react-i18next'
import type { components } from '../api/schema'
import { useMinorUnits } from '../api/useCurrencies'
import { Amount } from '../app/Amount'
import { dateFormatter } from '../lib/date'
import { ListGrid, listFeatures } from '../register/ListGrid'
import gridClasses from '../register/RegisterGrid.module.css'
import type { Start } from '../register/place'
import { ListControls, usePagedList } from '../register/usePagedList'
import { useFormatLocale } from '../settings/FormatSettings'
import { TransactionDetails } from './TransactionDetails'
import { SplitMark, activityName, priceText, quantityText } from './txnText'
import { INVESTMENT_TXNS } from './useInvestmentTxns'
import type { InvestmentTxn } from './useInvestmentTxns'

type Account = components['schemas']['AccountSummary']

const helper = createColumnHelper<typeof listFeatures, InvestmentTxn>()

/** Column ids in display order, each with its grid track. */
const WIDE = {
  date: '7rem',
  investment: 'minmax(8rem, 2fr)',
  activity: 'minmax(8rem, 2fr)',
  cleared: '2.5rem',
  quantity: '7rem',
  price: '7rem',
  total: '9rem',
}
/** On a phone the activity goes under the investment; the rest is in the details below. */
const NARROW = { date: '5rem', investment: 'minmax(0, 1fr)', total: '7.5rem' }
/** The same width as RegisterGrid.module.css narrows at. */
const NARROW_WINDOW = '(max-width: 48em)'
const TWO_LINES = 48

const NUMERIC = new Set(['quantity', 'price', 'total'])

/**
 * An investment account's transactions, the account's value, and the details of the one selected.
 *
 * @param start the transaction to open at, rather than the newest
 */
export function TransactionsView({ account, start }: { account: Account; start?: Start }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const units = useMinorUnits().data
  const list = usePagedList(INVESTMENT_TXNS, account.uid ?? '', start)
  const { currency, rows, shownKey } = list
  // The row shown below: the one the grid opens at, until another is selected.
  const [selected, setSelected] = useState<{ key: string; uid?: string }>()
  if (currency !== undefined && selected?.key !== shownKey) {
    const { startAt, landing } = list.grid
    const at = rows.find((r) => r.uid === startAt) ?? rows.at(landing === 'end' ? -1 : 0)
    setSelected({ key: shownKey, uid: at?.uid })
  }
  const shown = rows.find((r) => r.uid === selected?.uid)

  return (
    <>
      <ListControls controls={list.controls} />
      {currency !== undefined && units && (
        <>
          <Grid
            key={shownKey}
            list={list}
            currency={currency}
            digits={units(currency)}
            locale={locale}
            onSelect={(row) => setSelected({ key: shownKey, uid: row.uid })}
          />
          {list.empty && <Text c="dimmed">{t('investments.txns.empty')}</Text>}
          {rows.some((r) => r.splitAdjusted) && (
            <Text size="sm">
              <SplitMark /> {t('investments.txns.splitMeaning')}
            </Text>
          )}
          <Text ta="right" fw={700}>
            <Trans
              t={t}
              i18nKey="investments.txns.accountValue"
              components={[
                <Amount
                  key="value"
                  cents={account.valueCents ?? null}
                  currency={account.currency ?? ''}
                  units={units}
                  locale={locale}
                />,
              ]}
            />
          </Text>
          {shown && (
            <TransactionDetails row={shown} currency={currency} units={units} locale={locale} />
          )}
        </>
      )}
    </>
  )
}

function Grid({
  list,
  currency,
  digits,
  locale,
  onSelect,
}: {
  list: ReturnType<typeof usePagedList<InvestmentTxn>>
  currency: string
  digits: number
  locale?: string
  onSelect: (row: InvestmentTxn) => void
}) {
  const { t } = useTranslation()
  // Read before the first paint, not after it: the columns would jump.
  const narrow = useMediaQuery(NARROW_WINDOW, undefined, { getInitialValueInEffect: false })
  const layout: Record<string, string> = narrow ? NARROW : WIDE

  const columns = useMemo(() => {
    const date = dateFormatter(locale)
    const all = helper.columns([
      helper.accessor('postedOn', {
        id: 'date',
        header: () => t('investments.txns.column.date'),
        cell: (c) => date(c.getValue() ?? ''),
      }),
      helper.display({
        id: 'investment',
        header: () => t('investments.txns.column.investment'),
        cell: ({ row: { original: r } }) =>
          narrow ? (
            <>
              <span className={gridClasses.line}>{r.securityName}</span>
              <Text span inherit c="dimmed" className={gridClasses.line}>
                {activityName(t, r.activity)}
              </Text>
            </>
          ) : (
            r.securityName
          ),
      }),
      helper.display({
        id: 'activity',
        header: () => t('investments.txns.column.activity'),
        cell: ({ row: { original: r } }) => activityName(t, r.activity),
      }),
      helper.display({
        id: 'cleared',
        header: () => t('investments.txns.column.clearedShort'),
        cell: ({ row: { original: r } }) => {
          const state = r.voided ? 'void' : r.clearedState
          if (state !== 'void' && state !== 'cleared' && state !== 'reconciled') return null
          return (
            <span title={t(`register.state.${state}.name`)}>
              {t(`register.state.${state}.mark`)}
            </span>
          )
        },
      }),
      helper.display({
        id: 'quantity',
        header: () => t('investments.txns.column.quantity'),
        cell: ({ row: { original: r } }) => (
          <>
            {quantityText(r, locale)}
            {r.splitAdjusted && r.priceE10 == null && <SplitMark />}
          </>
        ),
      }),
      helper.display({
        id: 'price',
        header: () => t('investments.txns.column.price'),
        cell: ({ row: { original: r } }) => (
          <>
            {priceText(r, locale)}
            {r.splitAdjusted && r.priceE10 != null && <SplitMark />}
          </>
        ),
      }),
      helper.display({
        id: 'total',
        header: () => t('investments.txns.column.total'),
        cell: ({ row: { original: r } }) =>
          r.totalCents == null ? null : (
            <Amount cents={r.totalCents} currency={currency} units={() => digits} locale={locale} />
          ),
      }),
    ])
    return all.filter((c) => c.id !== undefined && c.id in layout)
  }, [t, locale, currency, digits, narrow, layout])

  return (
    <ListGrid
      {...list.grid}
      columns={columns}
      template={Object.values(layout).join(' ')}
      numeric={NUMERIC}
      label={t('investments.txns.grid')}
      columnLabel={(id) =>
        narrow && id === 'investment'
          ? t('investments.txns.investmentActivity')
          : t(`investments.txns.column.${id}`)
      }
      rowHeight={narrow ? TWO_LINES : undefined}
      className={narrow ? gridClasses.compact : undefined}
      onSelect={onSelect}
    />
  )
}
