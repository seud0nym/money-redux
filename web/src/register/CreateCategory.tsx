import { Alert, Button, Group, Modal, NativeSelect, Select, Stack, TextInput } from '@mantine/core'
import { useDebouncedValue } from '@mantine/hooks'
import { useState } from 'react'
import type { FormEvent, SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { useCategoryParents, useCreateCategory } from './useEntry'
import type { CategoryItem, CategoryKind } from './useEntry'

/** Categories go three levels deep (depth 0 to 2), so only the first two can have children. */
const MAX_PARENT_DEPTH = 1

const KINDS: readonly CategoryKind[] = ['expense', 'income']

export interface CreateCategoryProps {
  /** The name to start with. */
  name: string
  kind: CategoryKind
  /** Joins a category's path into its label. */
  pathSeparator: string
  onCreated: (category: CategoryItem) => void
  onClose: () => void
}

/** Events in the dialog stay there: React would pass them through the portal to the entry form. */
function stop(e: SyntheticEvent) {
  e.stopPropagation()
}

/** A dialog to create a category from the picker: its name, kind and optional parent. */
export function CreateCategory(props: CreateCategoryProps) {
  const { t } = useTranslation()
  return (
    <div style={{ display: 'contents' }} onKeyDown={stop} onSubmit={stop}>
      <Modal opened onClose={props.onClose} title={t('register.category.title')}>
        <CategoryForm {...props} />
      </Modal>
    </div>
  )
}

function CategoryForm({
  name: initialName,
  kind: initialKind,
  pathSeparator,
  onCreated,
  onClose,
}: CreateCategoryProps) {
  const { t } = useTranslation()
  const [name, setName] = useState(initialName)
  const [kind, setKind] = useState(initialKind)
  const [parent, setParent] = useState<{ value: string; label: string } | null>(null)
  const [search, setSearch] = useState('')
  const [q] = useDebouncedValue(
    search === parent?.label
      ? ''
      : search
          .split(pathSeparator.trim() || pathSeparator)
          .map((s) => s.trim())
          .join(':'),
    120,
  )
  const parents = useCategoryParents(kind, q)
  const create = useCreateCategory()

  const options = (parents.data ?? [])
    .filter((c) => c.uid && c.depth <= MAX_PARENT_DEPTH)
    .map((c) => ({ value: c.uid ?? '', label: (c.path ?? []).join(pathSeparator) }))
  if (parent && !options.some((o) => o.value === parent.value)) options.unshift(parent)

  function submit(e: FormEvent) {
    e.preventDefault()
    e.stopPropagation()
    if (create.isPending) return
    create.mutate({ name: name.trim(), kind, parentUid: parent?.value }, { onSuccess: onCreated })
  }

  const error = create.error ?? parents.error

  return (
    <form onSubmit={submit}>
      <Stack>
        <TextInput
          label={t('register.category.name')}
          value={name}
          data-autofocus
          onChange={(e) => setName(e.currentTarget.value)}
        />
        <NativeSelect
          label={t('register.category.kind')}
          value={kind}
          data={KINDS.map((k) => ({ value: k, label: t(`register.category.kinds.${k}`) }))}
          onChange={(e) => {
            setKind(e.currentTarget.value as CategoryKind)
            // A child takes its parent's kind, so a parent of the other kind no longer fits.
            setParent(null)
            setSearch('')
          }}
        />
        <Select
          label={t('register.category.parent')}
          placeholder={t('register.category.noParent')}
          searchable
          clearable
          data={options}
          value={parent?.value ?? null}
          filter={({ options: all }) => all}
          searchValue={search}
          onSearchChange={setSearch}
          onChange={(_, option) => setParent(option ?? null)}
        />
        {error && <Alert color="red">{errorText(t, error)}</Alert>}
        <Group justify="end">
          <Button variant="default" onClick={onClose}>
            {t('register.entry.cancel')}
          </Button>
          <Button type="submit" loading={create.isPending}>
            {t('register.category.create')}
          </Button>
        </Group>
      </Stack>
    </form>
  )
}
