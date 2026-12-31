import { Menu, Text } from '@mantine/core'
import { useRef } from 'react'
import { useTranslation } from 'react-i18next'
import { stateOf } from './mark'
import type { Mark } from './mark'
import type { MoveOrCopy } from './useMoveCopy'
import type { RegisterRow } from './useRegister'

/** A box in the window for a menu to open beside; with no size, a point. */
export type Box = Pick<DOMRect, 'left' | 'top' | 'width' | 'height'>

export interface TxnMenuProps {
  row: RegisterRow | undefined
  at: Box | undefined
  opened: boolean
  onClose: () => void
  /** Gives focus back to what the menu was opened from. */
  focusBack: () => void
  onEdit: (row: RegisterRow) => void
  onDelete: (row: RegisterRow) => void
  /** Opens the account at the other side of the row's transfer. */
  onGoTo: (accountUid: string, txnUid: string) => void
  onMark: (row: RegisterRow, mark: Mark) => void
  onMoveCopy: (row: RegisterRow, action: MoveOrCopy) => void
  /** Makes a bill from the transaction. */
  onRecur: (row: RegisterRow) => void
  /** Whether a bill can be made from a row. */
  canRecur: (row: RegisterRow) => boolean
  /** Whether its account's transactions can be moved out of it. */
  canMove: boolean
  /** Whether a transaction can be marked, moved or copied yet. */
  canMark: boolean
  onFind: () => void
}

const OUTSIDE = ['mousedown', 'touchstart']

/** Holds a menu to the room there is on the side it opens. */
function fitHeight({
  availableHeight,
  elements,
}: {
  availableHeight: number
  elements: { floating: HTMLElement }
}) {
  Object.assign(elements.floating.style, {
    maxHeight: `${Math.max(0, availableHeight)}px`,
    overflowY: 'auto',
  })
}

/** The actions on one transaction. */
export function TxnMenu({
  row,
  at,
  opened,
  onClose,
  focusBack,
  onEdit,
  onDelete,
  onGoTo,
  onMark,
  onMoveCopy,
  onRecur,
  canRecur,
  canMove,
  canMark,
  onFind,
}: TxnMenuProps) {
  const { t } = useTranslation()
  const dropdown = useRef<HTMLDivElement>(null)
  if (!row || !at) return null

  function dismiss() {
    if (dropdown.current?.contains(document.activeElement)) focusBack()
    onClose()
  }

  /** Focus goes back first: the action may take it, or a dialog of it return it there. */
  const does = (action: () => void) => () => {
    focusBack()
    action()
  }

  // One by one, as a DOMRect has none of its own to spread.
  const { left, top, width, height } = at
  const { accountUid, accountName, txnUid } = row.transfer ?? {}
  const state = stateOf(row)
  // An opening balance or a valuation belongs to its account.
  const canCopy = canMark && !row.investment && row.kind === 'standard'
  const marks = ['uncleared', 'cleared', ...(state === 'reconciled' ? [state] : []), 'void']
  return (
    <Menu
      opened={opened}
      onClose={dismiss}
      position="bottom-start"
      offset={2}
      // One too tall to fit below or above scrolls, so that every item can be reached.
      middlewares={{ flip: true, shift: true, size: { padding: 4, apply: fitHeight } }}
      returnFocus={false}
      // Not a key pressed outside, as by default: the one that opens the menu would close it.
      clickOutsideEvents={OUTSIDE}
      width={260}
    >
      {/* What is only beside the box: the menu opens there, and takes its name from it. */}
      <Menu.Target>
        <span
          aria-hidden
          aria-label={t('register.menu.name')}
          style={{ position: 'fixed', pointerEvents: 'none', left, top, width, height }}
        />
      </Menu.Target>
      <Menu.Dropdown
        ref={dropdown}
        // On Windows the menu key asks for the browser's menu as it is let go, when this has the focus.
        onContextMenu={(e) => e.preventDefault()}
        // Ctrl+F takes the focus to the filter.
        onBlur={(e) => {
          if (e.relatedTarget && !e.currentTarget.contains(e.relatedTarget)) onClose()
        }}
      >
        <Menu.Item
          disabled={row.investment}
          rightSection={<Keys name="edit" />}
          onClick={does(() => onEdit(row))}
        >
          {t('register.entry.edit')}
        </Menu.Item>
        <Menu.Item
          disabled={row.investment}
          rightSection={<Keys name="delete" />}
          onClick={does(() => onDelete(row))}
        >
          {t('register.entry.delete')}
        </Menu.Item>
        <Menu.Item disabled={!canCopy || !canMove} onClick={does(() => onMoveCopy(row, 'move'))}>
          {t('register.menu.move.item')}
        </Menu.Item>
        <Menu.Item disabled={!canCopy} onClick={does(() => onMoveCopy(row, 'copy'))}>
          {t('register.menu.copy.item')}
        </Menu.Item>
        <Menu.Item
          disabled={!canRecur(row)}
          rightSection={<Keys name="recur" />}
          onClick={does(() => onRecur(row))}
        >
          {t('register.entry.recur')}
        </Menu.Item>
        {accountUid && txnUid && (
          <Menu.Item
            style={{ overflowWrap: 'anywhere' }}
            onClick={does(() => onGoTo(accountUid, txnUid))}
          >
            {t('register.menu.goToAccount', { account: accountName })}
          </Menu.Item>
        )}
        <Menu.Divider />
        <div role="group" aria-label={t('register.menu.markAs')}>
          <Menu.Label aria-hidden>{t('register.menu.markAs')}</Menu.Label>
          <Menu.RadioGroup value={state} onChange={(mark) => onMark(row, mark as Mark)}>
            {marks.map((mark) => (
              <Menu.RadioItem
                key={mark}
                value={mark}
                disabled={row.investment || !canMark}
                closeMenuOnClick
                onClick={focusBack}
              >
                {t(`register.state.${mark}.name`)}
              </Menu.RadioItem>
            ))}
          </Menu.RadioGroup>
        </div>
        {row.investment && <Menu.Label>{t('errors.INVESTMENT_TXN')}</Menu.Label>}
        <Menu.Divider />
        <Menu.Item rightSection={<Keys name="find" />} onClick={does(onFind)}>
          {t('register.menu.find')}
        </Menu.Item>
      </Menu.Dropdown>
    </Menu>
  )
}

/** The keys that do the same in the register: not part of the item's name, and not for a phone. */
function Keys({ name }: { name: 'edit' | 'delete' | 'find' | 'recur' }) {
  const { t } = useTranslation()
  return (
    <Text size="xs" c="dimmed" visibleFrom="sm" aria-hidden>
      {t(`register.menu.keys.${name}`)}
    </Text>
  )
}
