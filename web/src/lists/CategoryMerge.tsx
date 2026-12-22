import { Alert, Button, Loader, Modal, NativeSelect, Stack } from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError } from '../api/errors'
import { listError } from './listError'
import { MergeConfirm } from './MergeConfirm'
import {
  type CategoryDetail,
  type CategoryItem,
  useAllCategories,
  useCategory,
  useMergeCategory,
} from './useLists'

/** Whether `path` is `under` or below it. */
function isWithin(path: string[], under: string[]): boolean {
  return under.length <= path.length && under.every((name, i) => path[i] === name)
}

function Steps({
  from,
  categories,
  onClose,
}: {
  from: CategoryDetail
  categories: CategoryItem[]
  onClose: () => void
}) {
  const { t } = useTranslation()
  const [version] = useState(from.version)
  const merge = useMergeCategory()
  const [intoUid, setIntoUid] = useState('')
  const [confirming, setConfirming] = useState(false)
  const join = (path?: string[]) => (path ?? []).join(t('register.pathSeparator'))

  // The same kind, and neither itself nor anything under it, as the server allows.
  const targets = categories.filter(
    (c) => c.kind === from.kind && !isWithin(c.path ?? [], from.path ?? []),
  )
  const into = targets.find((c) => c.uid === intoUid)

  if (confirming && into) {
    // The only conflict a category merge meets is between the two's subcategories.
    const clash = merge.error instanceof ApiError && merge.error.code === 'CONFLICT'
    return (
      <MergeConfirm
        from={join(from.path)}
        into={join(into.path)}
        error={
          merge.isError
            ? clash
              ? t('lists.merge.sameSubcategory')
              : listError(t, merge.error)
            : undefined
        }
        pending={merge.isPending}
        onCancel={onClose}
        onConfirm={() =>
          merge.mutate({ uid: from.uid ?? '', version, intoUid }, { onSuccess: onClose })
        }
      />
    )
  }
  return (
    <Stack>
      <NativeSelect
        label={t('lists.merge.into')}
        value={intoUid}
        onChange={(e) => setIntoUid(e.currentTarget.value)}
        data={[
          { value: '', label: t('lists.merge.choose') },
          ...targets.map((c) => ({ value: c.uid ?? '', label: join(c.path) })),
        ]}
      />
      <Button disabled={!into} onClick={() => setConfirming(true)}>
        {t('lists.merge.continue')}
      </Button>
    </Stack>
  )
}

export function CategoryMerge({ uid, onClose }: { uid: string; onClose: () => void }) {
  const { t } = useTranslation()
  const from = useCategory(uid)
  const categories = useAllCategories('', true)
  const failed = from.error ?? categories.error
  return (
    <Modal opened onClose={onClose} title={t('lists.merge.categoryTitle')}>
      {failed ? (
        <Alert color="red" role="alert">
          {listError(t, failed)}
        </Alert>
      ) : from.data && categories.data ? (
        <Steps from={from.data} categories={categories.data} onClose={onClose} />
      ) : (
        <Loader aria-label={t('lists.loading')} />
      )}
    </Modal>
  )
}
