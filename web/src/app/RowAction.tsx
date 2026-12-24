import { ActionIcon, Tooltip, VisuallyHidden } from '@mantine/core'
import type { Icon } from '@tabler/icons-react'
import { useEffect, useId, useRef, useState, type MouseEvent, type PointerEvent } from 'react'
import { Link } from 'react-router-dom'
import { ICON, ICON_BUTTON, TOOLTIP_EVENTS } from './iconButton'
import classes from './RowAction.module.css'

/** How long a finger is held on an icon to be told its name. */
export const LONG_PRESS_MS = 500
/** How long that name stays up. */
export const TOUCH_TOOLTIP_MS = 2500

export type RowActionProps = {
  icon: Icon
  /** The accessible name, which names the row. */
  label: string
  /** The action's name, as its tooltip says it. */
  title: string
  color?: string
  disabled?: boolean
  /** Why it is disabled, where that is worth saying. */
  reason?: string
  /** Set for an action that shows or hides something: whether it is shown. */
  expanded?: boolean
} & ({ to: string; onClick?: undefined } | { to?: undefined; onClick: () => void })

/**
 * One action at the end of a list's row: an icon, named by a tooltip on hover and keyboard focus. A
 * touch screen has neither, so holding the icon shows the name and does not do the action. A disabled
 * one can still be focused and held, to say why.
 */
export function RowAction({
  icon: Glyph,
  label,
  title,
  color = ICON_BUTTON.color,
  disabled = false,
  reason,
  expanded,
  to,
  onClick,
}: RowActionProps) {
  const reasonId = useId()
  const [shown, setShown] = useState(false)
  // Set by a long press, so that the click its release may send does nothing.
  const held = useRef(false)
  // A finger or pen is down on the icon.
  const touching = useRef(false)
  const press = useRef<number>(undefined)
  const hide = useRef<number>(undefined)

  useEffect(
    () => () => {
      window.clearTimeout(press.current)
      window.clearTimeout(hide.current)
    },
    [],
  )

  const show = () => {
    setShown(true)
    window.clearTimeout(hide.current)
    hide.current = window.setTimeout(() => setShown(false), TOUCH_TOOLTIP_MS)
  }
  const release = () => {
    touching.current = false
    window.clearTimeout(press.current)
  }

  const shared = {
    ...ICON_BUTTON,
    color,
    className: `${classes.action} ${color === ICON_BUTTON.color ? classes.plain : ''}`,
    'aria-label': label,
    'aria-expanded': expanded,
    'aria-describedby': reason ? reasonId : undefined,
    onPointerDown: (e: PointerEvent) => {
      held.current = false
      release()
      if (e.pointerType === 'mouse') return
      touching.current = true
      press.current = window.setTimeout(() => {
        held.current = true
        show()
      }, LONG_PRESS_MS)
    },
    onPointerUp: release,
    onPointerLeave: release,
    onPointerCancel: release,
    onKeyDown: () => {
      held.current = false
    },
    // A touch screen's long press would otherwise open the browser's menu over the tooltip.
    onContextMenu: (e: MouseEvent) => {
      if (touching.current || held.current) e.preventDefault()
    },
    onClick: (e: MouseEvent) => {
      if (held.current || disabled) {
        e.preventDefault()
        // A tap on an icon that cannot be used says why.
        if (!held.current && reason) show()
        held.current = false
        return
      }
      onClick?.()
    },
  }

  return (
    <>
      <Tooltip
        label={reason ? <Explained title={title} reason={reason} /> : title}
        events={TOOLTIP_EVENTS}
        opened={shown || undefined}
      >
        {to === undefined ? (
          <ActionIcon {...shared} data-disabled={disabled || undefined} aria-disabled={disabled}>
            <Glyph {...ICON} />
          </ActionIcon>
        ) : (
          <ActionIcon {...shared} component={Link} to={to}>
            <Glyph {...ICON} />
          </ActionIcon>
        )}
      </Tooltip>
      {reason && <VisuallyHidden id={reasonId}>{reason}</VisuallyHidden>}
    </>
  )
}

function Explained({ title, reason }: { title: string; reason: string }) {
  return (
    <>
      <div>{title}</div>
      <div>{reason}</div>
    </>
  )
}
