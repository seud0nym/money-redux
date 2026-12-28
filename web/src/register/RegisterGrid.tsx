import { useLongPress, useMediaQuery, useMergedRef } from '@mantine/hooks'
import { createColumnHelper, tableFeatures, useTable } from '@tanstack/react-table'
import { defaultRangeExtractor, useVirtualizer } from '@tanstack/react-virtual'
import type { Range } from '@tanstack/react-virtual'
import { useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState } from 'react'
import type { KeyboardEvent, MouseEvent, Ref, TouchEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { dateFormatter } from '../lib/date'
import { formatMoney } from '../lib/money'
import { Amount } from '../app/Amount'
import { LONG_PRESS_MS } from '../app/RowAction'
import { stateOf } from './mark'
import classes from './RegisterGrid.module.css'
import type { Box } from './TxnMenu'
import type { RegisterRow } from './useRegister'

export const ROW_HEIGHT = 32
export const HEADER_HEIGHT = 36

/** How close to a loaded edge, in rows, the grid reads the next page that way. */
const EDGE = 20

const features = tableFeatures({})
const helper = createColumnHelper<typeof features, RegisterRow>()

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

export interface RegisterGridProps {
  rows: RegisterRow[]
  currency: string
  /** The currency's minor units in the book: the scale of the rows' amounts. */
  digits: number
  locale?: string
  /** Where the grid opens: the first row (a jump) or the last (the newest rows). */
  landing: 'start' | 'end'
  hasPrevious: boolean
  hasNext: boolean
  /** Whether a page is being read; the grid asks for no other until it ends. */
  loading: boolean
  loadPrevious: () => void
  loadNext: () => void
  /**
   * A row the user selects, by a click or the keys that move; `quietly` when that was only on the way
   * to something else: ticking its box or opening its menu. Not the row the grid opens at.
   */
  onSelect?: (row: RegisterRow, quietly?: boolean) => void
  /** Enter or a double click on a row: edit it. */
  onEdit?: (row: RegisterRow) => void
  /** Delete on a row: delete it (after asking). */
  onDelete?: (row: RegisterRow) => void
  /** A right click or a long press on a row, or the menu key: open its menu beside the box. */
  onMenu?: (row: RegisterRow, at: Box) => void
  /** The grid's focusable element, to give focus back to it. */
  gridRef?: Ref<HTMLDivElement>
  /** Reconciling: C is a box ticked by a click on it, or Space on the selected row. */
  tick?: {
    isTicked: (row: RegisterRow) => boolean
    toggle: (row: RegisterRow) => void
    /** Rows auto-balance left out: highlighted, to be found. */
    isLeftOut?: (row: RegisterRow) => boolean
  }
  /** A row to select and scroll to; a new object asks again. */
  goTo?: { uid: string }
  /** The row to open at, if it is there, rather than the first or the last. */
  startAt?: string
}

/**
 * The register as a virtualised grid: only the rows in view are in the page. It reads more rows as
 * the view nears either loaded edge, and keeps the rows in view still when older rows are added
 * above them. Mount a new grid (a new `key`) for each new read, so it lands afresh.
 */
export function RegisterGrid({
  rows,
  currency,
  digits,
  locale,
  landing,
  hasPrevious,
  hasNext,
  loading,
  loadPrevious,
  loadNext,
  onSelect,
  onEdit,
  onDelete,
  onMenu,
  gridRef,
  tick,
  goTo,
  startAt,
}: RegisterGridProps) {
  const { t } = useTranslation()
  const idPrefix = useId()
  const scrollRef = useRef<HTMLDivElement>(null)
  const ref = useMergedRef(scrollRef, gridRef)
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

  const table = useTable({ features, columns, data: rows, getRowId: (r) => r.uid ?? '' })
  const tableRows = table.getRowModel().rows
  const count = tableRows.length

  // The active row, by id, so that rows added above it do not move it.
  const [activeId, setActiveId] = useState<string | undefined>(() => {
    if (tableRows.some((r) => r.id === startAt)) return startAt
    return landing === 'end' ? tableRows[count - 1]?.id : tableRows[0]?.id
  })
  const activeIndex = useMemo(
    () => (activeId === undefined ? -1 : tableRows.findIndex((r) => r.id === activeId)),
    [tableRows, activeId],
  )

  // The rows in view plus overscan, without the active row added below: the edges reads go by.
  const shown = useRef<{ first?: number; last?: number }>({})
  // Keeps the active row rendered even when scrolled out of view, so aria-activedescendant always
  // names a row in the page.
  const rangeExtractor = useCallback(
    (range: Range) => {
      const indexes = defaultRangeExtractor(range)
      shown.current = { first: indexes[0], last: indexes[indexes.length - 1] }
      if (activeIndex < 0 || indexes.includes(activeIndex)) return indexes
      return [...indexes, activeIndex].sort((a, b) => a - b)
    },
    [activeIndex],
  )

  // The virtualizer returns fresh functions each render by design; this app does not use the React
  // Compiler, so nothing memoises them.
  // eslint-disable-next-line react-hooks/incompatible-library
  const virtualizer = useVirtualizer({
    count,
    getScrollElement: () => scrollRef.current,
    estimateSize: () => ROW_HEIGHT,
    getItemKey: (index) => tableRows[index]?.id ?? index,
    overscan: 10,
    rangeExtractor,
    paddingStart: HEADER_HEIGHT,
    scrollPaddingStart: HEADER_HEIGHT,
    // Keeps the rows in view where they are when older rows are added above them.
    anchorTo: 'end',
    initialOffset: () =>
      landing === 'end' ? Math.max(0, HEADER_HEIGHT + count * ROW_HEIGHT - viewHeight()) : 0,
  })

  function viewHeight() {
    return scrollRef.current?.clientHeight ?? 0
  }

  // Land once, when the grid mounts.
  const landed = useRef(false)
  useLayoutEffect(() => {
    if (landed.current) return
    landed.current = true
    if (startAt !== undefined && activeId === startAt) {
      virtualizer.scrollToIndex(activeIndex, { align: 'center' })
    } else if (count > 0) {
      virtualizer.scrollToIndex(landing === 'end' ? count - 1 : 0, {
        align: landing === 'end' ? 'end' : 'start',
      })
    }
  }, [count, landing, virtualizer, startAt, activeId, activeIndex])

  const gone = useRef(goTo)
  useEffect(() => {
    if (goTo === gone.current) return
    gone.current = goTo
    if (!goTo) return
    const index = tableRows.findIndex((r) => r.id === goTo.uid)
    if (index < 0) return
    setActiveId(goTo.uid)
    virtualizer.scrollToIndex(index, { align: 'center' })
  }, [goTo, tableRows, virtualizer])

  // The entry form under the grid takes height from it as it opens or grows. Scroll by what that
  // hides of the active row, or, when that is not in view, of the last rows for a grid at its end.
  const activeNow = useRef(activeIndex)
  useEffect(() => {
    activeNow.current = activeIndex
  }, [activeIndex])
  useEffect(() => {
    const grid = scrollRef.current
    if (!grid) return
    let height = grid.clientHeight
    const observer = new ResizeObserver(() => {
      const before = height
      height = grid.clientHeight
      if (height >= before) return
      const top = grid.scrollTop
      const rowTop = HEADER_HEIGHT + activeNow.current * ROW_HEIGHT
      const rowBottom = rowTop + ROW_HEIGHT
      const activeShown =
        activeNow.current >= 0 && rowBottom > top + HEADER_HEIGHT && rowTop < top + before
      if (activeShown) grid.scrollTop = Math.max(top, rowBottom - height)
      else if (top + before >= grid.scrollHeight - 1) grid.scrollTop = grid.scrollHeight
    })
    observer.observe(grid)
    return () => observer.disconnect()
  }, [])

  // Read on as the view nears a loaded edge, or while there are no rows at all. Before the grid has
  // measured itself it shows no rows; that is not an edge, so nothing is read until it has.
  const items = virtualizer.getVirtualItems()
  const { first, last } = items.length > 0 ? shown.current : {}
  useEffect(() => {
    if (loading) return
    const atStart = count === 0 || (first !== undefined && first <= EDGE)
    const atEnd = count === 0 || (last !== undefined && last >= count - 1 - EDGE)
    if (hasPrevious && atStart) loadPrevious()
    else if (hasNext && atEnd) loadNext()
  }, [first, last, count, loading, hasPrevious, hasNext, loadPrevious, loadNext])

  function moveTo(index: number) {
    if (count === 0) return
    const target = Math.min(count - 1, Math.max(0, index))
    setActiveId(tableRows[target].id)
    virtualizer.scrollToIndex(target, { align: 'auto' })
    onSelect?.(tableRows[target].original)
  }

  /** The row an event is on; none for the heading or the space under the rows. */
  function rowAt(target: EventTarget) {
    const id = (target as Element).closest('[role="row"]')?.id
    return id ? tableRows.find((r) => rowId(r.id) === id) : undefined
  }

  function openMenu(row: (typeof tableRows)[number], at: Box) {
    setActiveId(row.id)
    onSelect?.(row.original, true)
    onMenu?.(row.original, at)
  }

  /** The selected row's menu, beside the row, which is brought into view. */
  function openActiveMenu() {
    const grid = scrollRef.current
    if (!grid || activeIndex < 0) return
    virtualizer.scrollToIndex(activeIndex, { align: 'auto' })
    const { left, top, bottom } = grid.getBoundingClientRect()
    const rowTop = top + HEADER_HEIGHT + activeIndex * ROW_HEIGHT - grid.scrollTop
    openMenu(tableRows[activeIndex], {
      left: Math.max(0, left),
      top: Math.max(top + HEADER_HEIGHT, Math.min(rowTop, bottom - ROW_HEIGHT)),
      width: 0,
      height: ROW_HEIGHT,
    })
  }

  // A long press: Android asks for the menu itself, perhaps before this has counted it, and an
  // iPhone never does.
  const touching = useRef(false)
  const held = useRef(false)
  const press = useLongPress(
    (e) => {
      const touch = (e as TouchEvent).touches[0]
      const row = e.target && rowAt(e.target)
      if (held.current || !touch || !row) return
      held.current = true
      openMenu(row, { left: touch.clientX, top: touch.clientY, width: 0, height: 0 })
    },
    {
      threshold: LONG_PRESS_MS,
      events: ['touch'],
      cancelOnMove: true,
      onStart: () => {
        touching.current = true
        held.current = false
      },
      onFinish: (e) => {
        // Letting go would otherwise click on the row, and close the menu.
        if (held.current && e.cancelable) e.preventDefault()
        touching.current = false
        held.current = false
      },
      onCancel: () => {
        touching.current = false
        held.current = false
      },
    },
  )

  function onContextMenu(e: MouseEvent<HTMLDivElement>) {
    const row = rowAt(e.target)
    if (row) {
      e.preventDefault()
      if (held.current) return
      held.current = touching.current
      openMenu(row, { left: e.clientX, top: e.clientY, width: 0, height: 0 })
    } else if (e.target === e.currentTarget && e.button !== 2) {
      // Asked for by a key, which is on the grid, as its rows never have the focus.
      e.preventDefault()
      openActiveMenu()
    }
  }

  function onKeyDown(e: KeyboardEvent<HTMLDivElement>) {
    if (onMenu && (e.key === 'ContextMenu' || (e.key === 'F10' && e.shiftKey))) {
      e.preventDefault()
      openActiveMenu()
      return
    }
    const active = activeIndex >= 0 ? tableRows[activeIndex].original : undefined
    if (active && e.key === 'Enter' && onEdit) {
      e.preventDefault()
      onEdit(active)
      return
    }
    if (active && e.key === ' ' && tick) {
      e.preventDefault()
      // Held down, it would tick and untick without end.
      if (!e.repeat) tick.toggle(active)
      return
    }
    if (active && e.key === 'Delete' && onDelete) {
      e.preventDefault()
      onDelete(active)
      return
    }
    const screen = Math.max(1, Math.floor((viewHeight() - HEADER_HEIGHT) / ROW_HEIGHT) - 1)
    // With no active row in view (it was deleted, say), keys start from the first row shown.
    const from = activeIndex >= 0 ? activeIndex : (first ?? 0)
    const moves: Record<string, number> = {
      ArrowDown: from + 1,
      ArrowUp: from - 1,
      PageDown: from + screen,
      PageUp: from - screen,
      Home: 0,
      End: count - 1,
    }
    if (!(e.key in moves)) return
    e.preventDefault()
    moveTo(moves[e.key])
  }

  const rowId = (id: string) => `${idPrefix}-row-${id}`
  const headers = table.getHeaderGroups()[0]?.headers ?? []

  return (
    <div
      ref={ref}
      className={ticking ? `${classes.grid} ${classes.ticking}` : classes.grid}
      role="grid"
      aria-label={t('register.grid')}
      aria-rowcount={count + 1}
      aria-activedescendant={activeIndex >= 0 ? rowId(tableRows[activeIndex].id) : undefined}
      tabIndex={0}
      onKeyDown={onKeyDown}
      data-menu={onMenu !== undefined || undefined}
      {...(onMenu && { ...press, onContextMenu })}
    >
      <div
        role="row"
        aria-rowindex={1}
        className={classes.header}
        style={{ gridTemplateColumns: template, height: HEADER_HEIGHT }}
      >
        {headers.map((h) => (
          <div
            key={h.id}
            role="columnheader"
            aria-label={t(`register.column.${h.column.id}`)}
            className={NUMERIC.has(h.column.id) ? classes.numeric : undefined}
          >
            <table.FlexRender header={h} />
          </div>
        ))}
      </div>
      <div
        role="rowgroup"
        style={{ height: virtualizer.getTotalSize() - HEADER_HEIGHT, position: 'relative' }}
      >
        {items.map((item) => {
          const row = tableRows[item.index]
          const active = item.index === activeIndex
          const leftOut = tick?.isLeftOut?.(row.original) ?? false
          return (
            <div
              key={row.id}
              id={rowId(row.id)}
              role="row"
              aria-rowindex={item.index + 2}
              aria-selected={active}
              data-voided={row.original.voided || undefined}
              data-left-out={leftOut || undefined}
              className={classes.row}
              style={{
                gridTemplateColumns: template,
                height: ROW_HEIGHT,
                transform: `translateY(${item.start - HEADER_HEIGHT}px)`,
              }}
              onClick={() => {
                setActiveId(row.id)
                onSelect?.(row.original)
              }}
              onDoubleClick={() => {
                setActiveId(row.id)
                onEdit?.(row.original)
              }}
            >
              {row.getAllCells().map((cell) =>
                tick && cell.column.id === 'cleared' ? (
                  <div
                    key={cell.id}
                    role="gridcell"
                    className={classes.tickCell}
                    onClick={(e) => {
                      e.stopPropagation()
                      setActiveId(row.id)
                      onSelect?.(row.original, true)
                      tick.toggle(row.original)
                    }}
                    // A double click is two ticks, not an edit.
                    onDoubleClick={(e) => e.stopPropagation()}
                  >
                    <span
                      role="checkbox"
                      aria-checked={tick.isTicked(row.original)}
                      aria-label={t(leftOut ? 'reconcile.tickLeftOut' : 'reconcile.tick', {
                        date: dateFormatter(locale)(row.original.postedOn ?? ''),
                        payee: row.original.payeeName ?? '',
                        amount: formatMoney(row.original.amountCents, currency, digits, locale),
                      })}
                      className={classes.box}
                    >
                      {tick.isTicked(row.original) && t('register.state.cleared.mark')}
                    </span>
                  </div>
                ) : (
                  <div
                    key={cell.id}
                    role="gridcell"
                    className={NUMERIC.has(cell.column.id) ? classes.numeric : undefined}
                  >
                    <table.FlexRender cell={cell} />
                  </div>
                ),
              )}
            </div>
          )
        })}
      </div>
    </div>
  )
}
