import { useMediaQuery } from '@mantine/hooks'
import { createColumnHelper } from '@tanstack/react-table'
import { useMemo } from 'react'
import { useTranslation } from 'react-i18next'
import { dateFormatter } from '../lib/date'
import { formatMoney } from '../lib/money'
import { Amount } from '../app/Amount'
import { ListGrid, listFeatures } from './ListGrid'
import type { ListGridProps } from './ListGrid'
import { stateOf } from './mark'
import classes from './RegisterGrid.module.css'
import type { RegisterRow } from './useRegister'

const helper = createColumnHelper<typeof listFeatures, RegisterRow>()

/** Column ids in display order, each with its grid track and whether it holds a number. */
const LAYOUT = [
  ['date', '7rem', false],
  ['number', '5rem', false],
  ['payee', 'minmax(8rem, 2fr)', false],
  ['category', 'minmax(8rem, 2fr)', false],
  ['memo', 'minmax(6rem, 1.5fr)', false],
  ['cleared', '2.5rem', false],
  ['amount', '8rem', true],
  ['balance', '8rem', true],
] as const
type ColumnId = (typeof LAYOUT)[number][0]

/** While reconciling, C comes first, so that it is in view however narrow the window. */
const TICK_LAYOUT: readonly (readonly [ColumnId, string])[] = [
  ['cleared', '3rem'],
  ...LAYOUT.filter(([id]) => id !== 'cleared').map(([id, track]) => [id, track] as const),
]
/** And in a narrow window, only what a statement is matched by. */
const NARROW_TICK_LAYOUT: readonly (readonly [ColumnId, string])[] = [
  ['cleared', '3rem'],
  ['date', '5.5rem'],
  ['payee', 'minmax(5rem, 1fr)'],
  ['amount', '6rem'],
  ['balance', '6rem'],
]
/** The same width as Entry.module.css narrows at. */
const NARROW = '(max-width: 48em)'

const NUMERIC = new Set<string>(LAYOUT.filter(([, , numeric]) => numeric).map(([id]) => id))

export interface RegisterGridProps extends Omit<
  ListGridProps<RegisterRow>,
  'columns' | 'template' | 'numeric' | 'label' | 'columnLabel' | 'rowHeight' | 'className' | 'tick'
> {
  currency: string
  /** The currency's minor units in the book: the scale of the rows' amounts. */
  digits: number
  locale?: string
  /** Reconciling: C is a box ticked by a click on it, or Space on the selected row. */
  tick?: {
    isTicked: (row: RegisterRow) => boolean
    toggle: (row: RegisterRow) => void
    /** Rows auto-balance left out: highlighted, to be found. */
    isLeftOut?: (row: RegisterRow) => boolean
  }
}

/** An account's register, or the transactions being reconciled, as a grid ({@link ListGrid}). */
export function RegisterGrid({ currency, digits, locale, tick, ...grid }: RegisterGridProps) {
  const { t } = useTranslation()
  // Read before the first paint, not after it: the columns would jump.
  const narrow = useMediaQuery(NARROW, undefined, { getInitialValueInEffect: false })
  const ticking = tick !== undefined
  const layout = useMemo<readonly (readonly [ColumnId, string])[]>(() => {
    if (!ticking) return LAYOUT.map(([id, track]) => [id, track] as const)
    return narrow ? NARROW_TICK_LAYOUT : TICK_LAYOUT
  }, [ticking, narrow])
  const template = layout.map(([, track]) => track).join(' ')

  const columns = useMemo(() => {
    const date = dateFormatter(locale)
    const money = (cents: number) => (
      <Amount cents={cents} currency={currency} units={() => digits} locale={locale} />
    )
    const separator = t('register.pathSeparator')
    const all = helper.columns([
      helper.accessor('postedOn', {
        id: 'date',
        header: () => t('register.column.date'),
        cell: (c) => date(c.getValue() ?? ''),
      }),
      helper.accessor('number', { id: 'number', header: () => t('register.column.number') }),
      helper.accessor('payeeName', { id: 'payee', header: () => t('register.column.payee') }),
      helper.display({
        id: 'category',
        header: () => t('register.column.category'),
        cell: ({ row: { original: r } }) => {
          if (r.kind === 'valuation') return t('register.valuation')
          if (r.splitCount > 1) return t('register.split')
          if (r.transfer) {
            const key = r.amountCents < 0 ? 'register.transferTo' : 'register.transferFrom'
            return t(key, { account: r.transfer.accountName })
          }
          return (r.categoryPath ?? []).join(separator)
        },
      }),
      helper.accessor('memo', { id: 'memo', header: () => t('register.column.memo') }),
      helper.display({
        id: 'cleared',
        header: () => t('register.column.clearedShort'),
        cell: ({ row: { original: r } }) => {
          const state = stateOf(r)
          if (state !== 'void' && state !== 'cleared' && state !== 'reconciled') return null
          return (
            <span title={t(`register.state.${state}.name`)}>
              {t(`register.state.${state}.mark`)}
            </span>
          )
        },
      }),
      helper.accessor('amountCents', {
        id: 'amount',
        header: () => t('register.column.amount'),
        cell: (c) => money(c.getValue()),
      }),
      helper.accessor('runningBalanceCents', {
        id: 'balance',
        header: () => t('register.column.balance'),
        cell: (c) => money(c.getValue()),
      }),
    ])
    return layout.map(([id]) => all.find((c) => c.id === id)!)
  }, [t, locale, currency, digits, layout])

  const isLeftOut = tick?.isLeftOut
  return (
    <ListGrid
      {...grid}
      columns={columns}
      template={template}
      numeric={NUMERIC}
      label={t('register.grid')}
      columnLabel={(id) => t(`register.column.${id}`)}
      className={ticking ? classes.ticking : undefined}
      tick={
        tick && {
          ...tick,
          column: 'cleared',
          mark: t('register.state.cleared.mark'),
          label: (row) =>
            t(isLeftOut?.(row) ? 'reconcile.tickLeftOut' : 'reconcile.tick', {
              date: dateFormatter(locale)(row.postedOn ?? ''),
              payee: row.payeeName ?? '',
              amount: formatMoney(row.amountCents, currency, digits, locale),
            }),
        }
      }
    />
  )
}
