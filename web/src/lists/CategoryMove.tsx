import { Alert, Button, Loader, Modal, NativeSelect, Stack } from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { ReadFailed } from '../app/ReadFailed'
import { isWithin } from './categoryTree'
import { listError } from './listError'
import {
  type CategoryDetail,
  type CategoryItem,
  useAllCategories,
  useCategory,
  useMoveCategory,
} from './useLists'

/** The deepest level the server allows: depth is 0 to 2. */
const MAX_DEPTH = 2
/** The option for no parent; a category's uid is never this. */
const TOP = 'top'

function Form({
  from,
  categories,
  unread,
  onClose,
}: {
  from: CategoryDetail
  categories: CategoryItem[]
  /** The categories could not be read again: what is chosen may not be where it says. */
  unread: boolean
  onClose: () => void
}) {
  const { t } = useTranslation()
  const [version] = useState(from.version)
  const move = useMoveCategory()
  const [choice, setChoice] = useState('')

  const own = categories.filter(
    (c) => c.kind === from.kind && isWithin(c.path ?? [], from.path ?? []),
  )
  // How many levels of subcategories come with it.
  const height = Math.max(0, ...own.map((c) => c.depth - from.depth))
  // What the server allows: the same kind, not itself or anything under it, and three levels at
  // most. Where it already is would change nothing, so that is left out too.
  const targets = categories.filter(
    (c) =>
      c.kind === from.kind &&
      c.uid !== from.parentUid &&
      !isWithin(c.path ?? [], from.path ?? []) &&
      c.depth + 1 + height <= MAX_DEPTH,
  )
  const options = [
    ...(from.parentUid ? [{ value: TOP, label: t('lists.move.top') }] : []),
    ...targets
      .map((c) => ({ value: c.uid ?? '', label: (c.path ?? []).join(t('register.pathSeparator')) }))
      .sort((a, b) => a.label.localeCompare(b.label)),
  ]
  const chosen = options.some((o) => o.value === choice)

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    if (!chosen) return
    move.mutate(
      { uid: from.uid ?? '', version, parentUid: choice === TOP ? null : choice },
      { onSuccess: onClose },
    )
  }

  return (
    <form onSubmit={submit} noValidate>
      <Stack>
        <NativeSelect
          label={t('lists.move.under')}
          value={choice}
          onChange={(e) => setChoice(e.currentTarget.value)}
          data={[{ value: '', label: t('lists.merge.choose') }, ...options]}
        />
        {move.isError && (
          <Alert color="red" role="alert">
            {listError(t, move.error)}
          </Alert>
        )}
        <Button type="submit" disabled={!chosen || unread} loading={move.isPending}>
          {t('lists.move.submit')}
        </Button>
      </Stack>
    </form>
  )
}

export function CategoryMove({ uid, onClose }: { uid: string; onClose: () => void }) {
  const { t } = useTranslation()
  const from = useCategory(uid)
  const categories = useAllCategories('', true)
  const failed = from.error ?? categories.error
  return (
    <Modal opened onClose={onClose} title={t('lists.move.title')}>
      {/* A later read that fails is said beside the form, which keeps what was typed. */}
      {failed && (
        <ReadFailed
          message={listError(t, failed)}
          onRetry={() => {
            void from.refetch()
            void categories.refetch()
          }}
        />
      )}
      {from.data && categories.data ? (
        <Form
          from={from.data}
          categories={categories.data}
          unread={failed !== null}
          onClose={onClose}
        />
      ) : (
        !failed && <Loader aria-label={t('lists.loading')} />
      )}
    </Modal>
  )
}
