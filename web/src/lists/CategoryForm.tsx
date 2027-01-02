import { Alert, Button, Loader, Modal, Stack, Switch, TextInput } from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { listError } from './listError'
import { type CategoryDetail, useCategory, useSaveCategory } from './useLists'

function Form({ category, onClose }: { category: CategoryDetail; onClose: () => void }) {
  const { t } = useTranslation()
  const save = useSaveCategory()
  // The version the form was filled from, whatever is read again while it is open.
  const [version] = useState(category.version)
  const [name, setName] = useState(category.name ?? '')
  const [hidden, setHidden] = useState(category.hidden)
  const [missing, setMissing] = useState(false)

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    setMissing(!name.trim())
    if (!name.trim()) return
    save.mutate(
      { uid: category.uid ?? '', version, name: name.trim(), hidden },
      { onSuccess: onClose },
    )
  }

  return (
    <form onSubmit={submit} noValidate>
      <Stack>
        <TextInput
          label={t('lists.name')}
          value={name}
          onChange={(e) => setName(e.currentTarget.value)}
          error={missing && !name.trim() ? t('lists.required') : undefined}
        />
        <Switch
          label={t('lists.hiddenTag')}
          checked={hidden}
          onChange={(e) => setHidden(e.currentTarget.checked)}
        />
        {save.isError && (
          <Alert color="red" role="alert">
            {listError(t, save.error)}
          </Alert>
        )}
        <Button type="submit" loading={save.isPending}>
          {t('lists.save')}
        </Button>
      </Stack>
    </form>
  )
}

export function CategoryForm({ uid, onClose }: { uid: string; onClose: () => void }) {
  const { t } = useTranslation()
  const category = useCategory(uid)
  return (
    <Modal opened onClose={onClose} title={t('lists.categories.editTitle')}>
      {/* A later read that fails is said beside the form, which keeps what was typed. */}
      {category.isError && (
        <Alert color="red" role="alert" mb="sm">
          {listError(t, category.error)}
        </Alert>
      )}
      {category.data ? (
        <Form category={category.data} onClose={onClose} />
      ) : (
        !category.isError && <Loader aria-label={t('lists.loading')} />
      )}
    </Modal>
  )
}
