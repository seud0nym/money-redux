import { Group, Switch, TextInput, Title } from '@mantine/core'
import { useTranslation } from 'react-i18next'

/** A list page's title, search box and switch for hidden entries. */
export function ListHeader({
  title,
  search,
  onSearch,
  showHidden,
  onShowHidden,
}: {
  title: string
  search: string
  onSearch: (search: string) => void
  showHidden: boolean
  onShowHidden: (showHidden: boolean) => void
}) {
  const { t } = useTranslation()
  return (
    <Group justify="space-between" align="flex-end">
      <Title order={1}>{title}</Title>
      <Group align="flex-end">
        <TextInput
          label={t('lists.search')}
          value={search}
          onChange={(e) => onSearch(e.currentTarget.value)}
        />
        <Switch
          label={t('lists.showHidden')}
          checked={showHidden}
          onChange={(e) => onShowHidden(e.currentTarget.checked)}
        />
      </Group>
    </Group>
  )
}
