import { useMergedRef } from '@mantine/hooks'
import { tableFeatures, useTable } from '@tanstack/react-table'
import type { ColumnDef, RowData } from '@tanstack/react-table'
import { defaultRangeExtractor, useVirtualizer } from '@tanstack/react-virtual'
import type { Range } from '@tanstack/react-virtual'
import { useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState } from 'react'
import type { KeyboardEvent, ReactNode, Ref } from 'react'
import classes from './RegisterGrid.module.css'

export const ROW_HEIGHT = 32
export const HEADER_HEIGHT = 36

/** How close to a loaded edge, in rows, the grid reads the next page that way. */
const EDGE = 20

export const listFeatures = tableFeatures({})
export type ListColumn<Row extends RowData> = ColumnDef<typeof listFeatures, Row, unknown>

/** What the grid itself needs of a row. */
export interface ListRow {
  uid?: string
  voided: boolean
}

export interface ListGridProps<Row extends ListRow> {
  rows: Row[]
  /** The columns in display order, each with an id. */
  columns: ListColumn<Row>[]
  /** The columns' grid tracks. */
  template: string
  /** The ids of the columns that hold numbers. */
  numeric: ReadonlySet<string>
  /** The grid's accessible name, and a column's by its id. */
  label: string
  columnLabel: (id: string) => string
  rowHeight?: number
  /** Added to the grid's own. */
  className?: string
  /** Where the grid opens: the first row (a jump) or the last (the newest rows). */
  landing: 'start' | 'end'
  hasPrevious: boolean
  hasNext: boolean
  /** Whether a page is being read; the grid asks for no other until it ends. */
  loading: boolean
  loadPrevious: () => void
  loadNext: () => void
  /**
   * A row the user selects, by a click or the keys that move; `ticked` when the click was on its box.
   * Not the row the grid opens at.
   */
  onSelect?: (row: Row, ticked?: boolean) => void
  /** Enter or a double click on a row: edit it. */
  onEdit?: (row: Row) => void
  /** Delete on a row: delete it (after asking). */
  onDelete?: (row: Row) => void
  /** The grid's focusable element, to give focus back to it. */
  gridRef?: Ref<HTMLDivElement>
  /** A column shown as a box, ticked by a click on it, or by Space on the selected row. */
  tick?: {
    column: string
    label: (row: Row) => string
    mark: ReactNode
    isTicked: (row: Row) => boolean
    toggle: (row: Row) => void
    /** Rows to highlight, to be found. */
    isLeftOut?: (row: Row) => boolean
  }
  /** A row to select and scroll to; a new object asks again. */
  goTo?: { uid: string }
}

/**
 * A list of transactions as a virtualised grid: only the rows in view are in the page. It reads more rows as
 * the view nears either loaded edge, and keeps the rows in view still when older rows are added
 * above them. Mount a new grid (a new `key`) for each new read, so it lands afresh.
 */
export function ListGrid<Row extends ListRow>({
  rows,
  columns,
  template,
  numeric,
  label,
  columnLabel,
  rowHeight = ROW_HEIGHT,
  className,
  landing,
  hasPrevious,
  hasNext,
  loading,
  loadPrevious,
  loadNext,
  onSelect,
  onEdit,
  onDelete,
  gridRef,
  tick,
  goTo,
}: ListGridProps<Row>) {
  const idPrefix = useId()
  const scrollRef = useRef<HTMLDivElement>(null)
  const ref = useMergedRef(scrollRef, gridRef)
  const table = useTable({
    features: listFeatures,
    columns,
    data: rows,
    getRowId: (r) => r.uid ?? '',
  })
  const tableRows = table.getRowModel().rows
  const count = tableRows.length

  // The active row, by id, so that rows added above it do not move it.
  const [activeId, setActiveId] = useState<string | undefined>(() =>
    landing === 'end' ? tableRows[count - 1]?.id : tableRows[0]?.id,
  )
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
    estimateSize: () => rowHeight,
    getItemKey: (index) => tableRows[index]?.id ?? index,
    overscan: 10,
    rangeExtractor,
    paddingStart: HEADER_HEIGHT,
    scrollPaddingStart: HEADER_HEIGHT,
    // Keeps the rows in view where they are when older rows are added above them.
    anchorTo: 'end',
    initialOffset: () =>
      landing === 'end' ? Math.max(0, HEADER_HEIGHT + count * rowHeight - viewHeight()) : 0,
  })

  function viewHeight() {
    return scrollRef.current?.clientHeight ?? 0
  }

  // Land once, when the grid mounts.
  const landed = useRef(false)
  useLayoutEffect(() => {
    if (landed.current) return
    landed.current = true
    if (count > 0) {
      virtualizer.scrollToIndex(landing === 'end' ? count - 1 : 0, {
        align: landing === 'end' ? 'end' : 'start',
      })
    }
  }, [count, landing, virtualizer])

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
      const rowTop = HEADER_HEIGHT + activeNow.current * rowHeight
      const rowBottom = rowTop + rowHeight
      const activeShown =
        activeNow.current >= 0 && rowBottom > top + HEADER_HEIGHT && rowTop < top + before
      if (activeShown) grid.scrollTop = Math.max(top, rowBottom - height)
      else if (top + before >= grid.scrollHeight - 1) grid.scrollTop = grid.scrollHeight
    })
    observer.observe(grid)
    return () => observer.disconnect()
  }, [rowHeight])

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

  function onKeyDown(e: KeyboardEvent<HTMLDivElement>) {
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
    const screen = Math.max(1, Math.floor((viewHeight() - HEADER_HEIGHT) / rowHeight) - 1)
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
      className={className ? `${classes.grid} ${className}` : classes.grid}
      role="grid"
      aria-label={label}
      aria-rowcount={count + 1}
      aria-activedescendant={activeIndex >= 0 ? rowId(tableRows[activeIndex].id) : undefined}
      tabIndex={0}
      onKeyDown={onKeyDown}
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
            aria-label={columnLabel(h.column.id)}
            className={numeric.has(h.column.id) ? classes.numeric : undefined}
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
                height: rowHeight,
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
                tick && cell.column.id === tick.column ? (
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
                      aria-label={tick.label(row.original)}
                      className={classes.box}
                    >
                      {tick.isTicked(row.original) && tick.mark}
                    </span>
                  </div>
                ) : (
                  <div
                    key={cell.id}
                    role="gridcell"
                    className={numeric.has(cell.column.id) ? classes.numeric : undefined}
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
