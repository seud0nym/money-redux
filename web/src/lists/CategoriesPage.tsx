import { Alert, Badge, Loader, Stack, Table, Text, Title } from '@mantine/core'
import { useDebouncedValue } from '@mantine/hooks'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { CategoryForm } from './CategoryForm'
import { CategoryMerge } from './CategoryMerge'
import { listError } from './listError'
import { ListHeader } from './ListHeader'
import { RowActions } from './RowActions'
import { type CategoryItem, useAllCategories, useHideCategory } from './useLists'

/** How far each level of subcategory is indented. */
const INDENT_REM = 1.5

export function CategoriesPage() {
  const { t } = useTranslation()
  const [search, setSearch] = useState('')
  const [showHidden, setShowHidden] = useState(false)
  const [query] = useDebouncedValue(search.trim(), 200)
  const categories = useAllCategories(query, showHidden)
  const hide = useHideCategory()
  const [editing, setEditing] = useState<CategoryItem | null>(null)
  const [merging, setMerging] = useState<CategoryItem | null>(null)
  const path = (c: CategoryItem) => (c.path ?? []).join(t('register.pathSeparator'))

  // Path order, level by level, so a subcategory follows its parent. A search answers best match
  // first, and then each row shows its whole path.
  const all = [...(categories.data ?? [])].sort((a, b) => {
    const [x, y] = [a.path ?? [], b.path ?? []]
    for (let i = 0; i < Math.min(x.length, y.length); i++) {
      const order = x[i].localeCompare(y[i])
      if (order) return order
    }
    return x.length - y.length
  })

  return (
    <Stack>
      <ListHeader
        title={t('lists.categories.title')}
        search={search}
        onSearch={setSearch}
        showHidden={showHidden}
        onShowHidden={setShowHidden}
      />
      {categories.isPending && <Loader aria-label={t('lists.loading')} />}
      {categories.isError && <Alert color="red">{t('lists.categories.failed')}</Alert>}
      {hide.isError && (
        <Alert color="red" role="alert">
          {listError(t, hide.error)}
        </Alert>
      )}
      {categories.isSuccess && all.length === 0 && (
        <Text c="dimmed">{t('lists.categories.empty')}</Text>
      )}
      {(['expense', 'income'] as const).map((kind) => {
        const rows = all.filter((c) => c.kind === kind)
        if (rows.length === 0) return null
        const title = t(`register.category.kinds.${kind}`)
        return (
          <Stack key={kind} gap="xs" component="section" aria-label={title}>
            <Title order={2} size="h4">
              {title}
            </Title>
            <Table>
              <Table.Tbody>
                {rows.map((c) => (
                  <Table.Tr key={c.uid}>
                    <Table.Td>
                      <Text span style={{ paddingLeft: query ? 0 : `${c.depth * INDENT_REM}rem` }}>
                        {query ? path(c) : c.name}
                      </Text>
                      {c.hidden && (
                        <Badge ml="xs" variant="light" color="gray">
                          {t('lists.hiddenTag')}
                        </Badge>
                      )}
                    </Table.Td>
                    <Table.Td>
                      <RowActions
                        name={path(c)}
                        hidden={c.hidden}
                        disabled={hide.isPending}
                        onEdit={() => setEditing(c)}
                        onHide={() => hide.mutate({ uid: c.uid ?? '', hidden: !c.hidden })}
                        onMerge={() => setMerging(c)}
                      />
                    </Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </Stack>
        )
      })}
      {editing && <CategoryForm uid={editing.uid ?? ''} onClose={() => setEditing(null)} />}
      {merging && <CategoryMerge uid={merging.uid ?? ''} onClose={() => setMerging(null)} />}
    </Stack>
  )
}
