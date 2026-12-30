import { Text } from '@mantine/core'
import { useMediaQuery } from '@mantine/hooks'
import { createColumnHelper } from '@tanstack/react-table'
import { useMemo } from 'react'
import { useTranslation } from 'react-i18next'
import { dateFormatter } from '../lib/date'
import { formatMoney } from '../lib/money'
import { Amount } from '../app/Amount'
import { directionOf, shownBalance, typeNames } from './entryTypes'
import { ListGrid, listFeatures } from './ListGrid'
import type { ListGridProps } from './ListGrid'
import { stateOf } from './mark'
import classes from './RegisterGrid.module.css'
import { payeeStandIn, rowName } from './rowName'
import type { RegisterRow } from './useRegister'

const helper = createColumnHelper<typeof listFeatures, RegisterRow>()

type ColumnId = 'number' | 'date' | 'payee' | 'cleared' | 'first' | 'second' | 'balance'
type Layout = Partial<Record<ColumnId, string>>

/** Column ids in display order, each with its grid track: Money's order. */
const WIDE: Layout = {
  number: '4rem',
  date: '6.5rem',
  payee: 'minmax(7rem, 1fr)',
  cleared: '1.5rem',
  first: '7.5rem',
  second: '7.5rem',
  balance: '7.5rem',
}
const LOAN: Layout = {
  date: '6.5rem',
  number: '6rem',
  payee: 'minmax(7rem, 1fr)',
  first: '7.5rem',
  second: '7.5rem',
  balance: '7.5rem',
}
/**
 * In a narrow window a row has two lines (RegisterGrid.module.css): the date and payee, and under
 * them the two amounts and the balance. The number and C are in the form.
 */
const NARROW: readonly ColumnId[] = ['date', 'payee', 'first', 'second', 'balance']
/** A row whose figures are too wide for this takes more room for them, so none is cut off or overlaid. */
const NARROW_TEMPLATE =
  'minmax(max-content, 1fr) minmax(max-content, 1fr) minmax(max-content, 1.2fr)'
const TWO_LINES = 48
/** While reconciling, C comes first, so that it is in view however narrow the window. */
const TICK_TRACK = '3rem'
const NARROW_TICK_TRACK = '2.5rem'
/** The same width as Entry.module.css narrows at. */
const NARROW_WINDOW = '(max-width: 48em)'

const NUMERIC = new Set<string>(['first', 'second', 'balance'])

function layoutOf(loan: boolean, narrow: boolean, ticking: boolean) {
  const wide = loan ? LOAN : WIDE
  const ids = (narrow ? NARROW : (Object.keys(wide) as ColumnId[])).filter(
    (id) => !ticking || id !== 'cleared',
  )
  const tracks = narrow ? NARROW_TEMPLATE : ids.map((id) => wide[id]).join(' ')
  if (!ticking) return { ids, template: tracks }
  return {
    ids: ['cleared' as const, ...ids],
    template: `${narrow ? NARROW_TICK_TRACK : TICK_TRACK} ${tracks}`,
  }
}

export interface RegisterGridProps extends Omit<
  ListGridProps<RegisterRow>,
  'columns' | 'template' | 'numeric' | 'label' | 'columnLabel' | 'rowHeight' | 'className' | 'tick'
> {
  /** The kind of account, which names the two amounts. */
  kind: string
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

/**
 * An account's register, or the transactions being reconciled, as a grid ({@link ListGrid}). An
 * amount is in one of two columns, by which way it goes, and has no sign. A loan's row has the whole
 * payment and the part of it that comes off the loan; one that adds to the loan is a negative part.
 */
export function RegisterGrid({ kind, currency, digits, locale, tick, ...grid }: RegisterGridProps) {
  const { t } = useTranslation()
  // Read before the first paint, not after it: the columns would jump.
  const narrow = useMediaQuery(NARROW_WINDOW, undefined, { getInitialValueInEffect: false })
  const ticking = tick !== undefined
  const names = typeNames(kind)
  const loan = names === undefined
  const first = t(names ? `register.type.${names.out}` : 'register.type.payment')
  const second = t(names ? `register.type.${names.in}` : 'register.entry.principal')
  const { ids, template } = useMemo(() => layoutOf(loan, narrow, ticking), [loan, narrow, ticking])

  /** A column's name in full, for its heading's accessible name. */
  function columnName(id: string) {
    switch (id) {
      case 'number':
        return t(loan ? 'register.entry.paymentNumber' : 'register.column.number')
      case 'first':
        return first
      case 'second':
        return second
      default:
        return t(`register.column.${id}`)
    }
  }

  const columns = useMemo(() => {
    const date = dateFormatter(locale)
    const money = (cents: number) => (
      <Amount cents={cents} currency={currency} units={() => digits} locale={locale} />
    )
    /** The amount without its sign, in the column of its direction. */
    const going = (r: RegisterRow, direction: 'out' | 'in') =>
      directionOf(r.amountCents) === direction ? money(Math.abs(r.amountCents)) : null
    const all = helper.columns([
      helper.accessor('number', {
        id: 'number',
        header: () =>
          t(loan ? 'register.column.paymentNumberShort' : 'register.column.numberShort'),
      }),
      helper.accessor('postedOn', {
        id: 'date',
        header: () => t('register.column.date'),
        cell: (c) => date(c.getValue() ?? ''),
      }),
      helper.display({
        id: 'payee',
        header: () => t('register.column.payee'),
        cell: ({ row: { original: r } }) =>
          r.payeeName || (
            <Text span inherit fs="italic" c="dimmed">
              {payeeStandIn(t, r)}
            </Text>
          ),
      }),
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
      helper.display({
        id: 'first',
        header: first,
        cell: ({ row: { original: r } }) => {
          if (!loan) return going(r, 'out')
          return r.paymentCents == null ? null : money(r.paymentCents)
        },
      }),
      helper.display({
        id: 'second',
        header: second,
        cell: ({ row: { original: r } }) => (loan ? money(r.amountCents) : going(r, 'in')),
      }),
      helper.accessor('runningBalanceCents', {
        id: 'balance',
        header: () => t('register.column.balance'),
        cell: (c) => money(shownBalance(kind, c.getValue())),
      }),
    ])
    return ids.map((id) => all.find((c) => c.id === id)!)
  }, [t, locale, currency, digits, kind, loan, first, second, ids])

  const isLeftOut = tick?.isLeftOut
  return (
    <ListGrid<RegisterRow>
      {...grid}
      columns={columns}
      template={template}
      numeric={NUMERIC}
      label={t('register.grid')}
      columnLabel={columnName}
      rowHeight={narrow ? TWO_LINES : undefined}
      className={narrow ? classes.twoLines : classes.oneLine}
      tick={
        tick && {
          ...tick,
          column: 'cleared',
          mark: t('register.state.cleared.mark'),
          label: (row) =>
            t(isLeftOut?.(row) ? 'reconcile.tickLeftOut' : 'reconcile.tick', {
              date: dateFormatter(locale)(row.postedOn ?? ''),
              payee: rowName(t, row),
              amount: formatMoney(row.amountCents, currency, digits, locale),
            }),
        }
      }
    />
  )
}
