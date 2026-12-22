import { Button, Group } from '@mantine/core'
import { useTranslation } from 'react-i18next'

/** Edit, hide or unhide, and merge, for one row. */
export function RowActions({
  name,
  hidden,
  disabled,
  onEdit,
  onHide,
  onMerge,
}: {
  name: string
  hidden: boolean
  disabled: boolean
  onEdit: () => void
  onHide: () => void
  onMerge: () => void
}) {
  const { t } = useTranslation()
  const action = (label: string, named: string, onClick: () => void) => (
    <Button
      variant="subtle"
      size="compact-sm"
      aria-label={named}
      disabled={disabled}
      onClick={onClick}
    >
      {label}
    </Button>
  )
  return (
    <Group gap="xs" justify="flex-end" wrap="nowrap">
      {action(t('lists.edit'), t('lists.editNamed', { name }), onEdit)}
      {hidden
        ? action(t('lists.unhide'), t('lists.unhideNamed', { name }), onHide)
        : action(t('lists.hide'), t('lists.hideNamed', { name }), onHide)}
      {action(t('lists.merge.open'), t('lists.merge.openNamed', { name }), onMerge)}
    </Group>
  )
}
