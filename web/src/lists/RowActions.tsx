import { Group } from '@mantine/core'
import {
  IconArrowMerge,
  IconEye,
  IconEyeOff,
  IconFolderSymlink,
  IconPencil,
} from '@tabler/icons-react'
import { useTranslation } from 'react-i18next'
import { RowAction } from '../app/RowAction'

/** Edit, hide or unhide, move (where rows have parents) and merge, for one row. */
export function RowActions({
  name,
  hidden,
  disabled,
  onEdit,
  onHide,
  onMove,
  onMerge,
}: {
  name: string
  hidden: boolean
  disabled: boolean
  onEdit: () => void
  onHide: () => void
  onMove?: () => void
  onMerge: () => void
}) {
  const { t } = useTranslation()
  return (
    <Group gap="xs" justify="flex-end" wrap="nowrap">
      <RowAction
        icon={IconPencil}
        label={t('lists.editNamed', { name })}
        title={t('lists.edit')}
        disabled={disabled}
        onClick={onEdit}
      />
      <RowAction
        icon={hidden ? IconEye : IconEyeOff}
        label={t(hidden ? 'lists.unhideNamed' : 'lists.hideNamed', { name })}
        title={t(hidden ? 'lists.unhide' : 'lists.hide')}
        disabled={disabled}
        onClick={onHide}
      />
      {onMove && (
        <RowAction
          icon={IconFolderSymlink}
          label={t('lists.move.openNamed', { name })}
          title={t('lists.move.open')}
          disabled={disabled}
          onClick={onMove}
        />
      )}
      <RowAction
        icon={IconArrowMerge}
        label={t('lists.merge.openNamed', { name })}
        title={t('lists.merge.open')}
        disabled={disabled}
        onClick={onMerge}
      />
    </Group>
  )
}
