import { IconChevronDown, IconChevronRight, IconFold, IconFoldDown } from '@tabler/icons-react'
import { useTranslation } from 'react-i18next'
import { RowAction } from './RowAction'

/** Collapses or expands one group of a list, named for the group. */
export function CollapseButton({
  name,
  collapsed,
  onToggle,
}: {
  name: string
  collapsed: boolean
  onToggle: () => void
}) {
  const { t } = useTranslation()
  return (
    <RowAction
      icon={collapsed ? IconChevronRight : IconChevronDown}
      label={t(collapsed ? 'collapse.expandNamed' : 'collapse.collapseNamed', { name })}
      title={t(collapsed ? 'collapse.expand' : 'collapse.collapse')}
      expanded={!collapsed}
      onClick={onToggle}
    />
  )
}

/** Collapses every group of a list, or expands them all once none shown is open. */
export function CollapseAllButton({
  collapsed,
  onCollapse,
  onExpand,
}: {
  /** True when every group shown is collapsed. */
  collapsed: boolean
  onCollapse: () => void
  onExpand: () => void
}) {
  const { t } = useTranslation()
  const label = t(collapsed ? 'collapse.expandAll' : 'collapse.all')
  return (
    <RowAction
      icon={collapsed ? IconFoldDown : IconFold}
      label={label}
      title={label}
      expanded={!collapsed}
      onClick={collapsed ? onExpand : onCollapse}
    />
  )
}
