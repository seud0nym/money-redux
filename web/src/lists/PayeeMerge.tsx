import { Button, Loader, Modal, NativeSelect, Stack, TextInput } from '@mantine/core'
import { useDebouncedValue } from '@mantine/hooks'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { ReadFailed } from '../app/ReadFailed'
import { listError } from './listError'
import { MergeConfirm } from './MergeConfirm'
import { type PayeeDetail, useMergePayee, useMergeTargets, usePayee } from './useLists'

function Steps({
  from,
  unread,
  onClose,
}: {
  from: PayeeDetail
  /** The payee could not be read again. */
  unread: boolean
  onClose: () => void
}) {
  const { t } = useTranslation()
  const [version] = useState(from.version)
  const [search, setSearch] = useState('')
  const [query] = useDebouncedValue(search.trim(), 200)
  const targets = useMergeTargets(query)
  const merge = useMergePayee()
  // Kept with its name, which a later search may no longer list.
  const [into, setInto] = useState<{ uid: string; name: string }>()
  const [confirming, setConfirming] = useState(false)

  const found = (targets.data ?? []).filter((p) => p.uid !== from.uid)
  const options = found.map((p) => ({ value: p.uid ?? '', label: p.name ?? '' }))
  if (into && !options.some((o) => o.value === into.uid)) {
    options.unshift({ value: into.uid, label: into.name })
  }

  // Said on both steps: it holds the merge back.
  const unfound = targets.isError && (
    <ReadFailed message={t('lists.payees.failed')} onRetry={() => void targets.refetch()} />
  )

  if (confirming && into) {
    return (
      <>
        {unfound}
        <MergeConfirm
          from={from.name ?? ''}
          into={into.name}
          error={merge.isError ? listError(t, merge.error) : undefined}
          pending={merge.isPending}
          disabled={unread || targets.isError}
          onCancel={onClose}
          onConfirm={() =>
            merge.mutate(
              { uid: from.uid ?? '', version, intoUid: into.uid },
              { onSuccess: onClose },
            )
          }
        />
      </>
    )
  }
  return (
    <Stack>
      <TextInput
        label={t('lists.merge.findPayee')}
        value={search}
        onChange={(e) => setSearch(e.currentTarget.value)}
      />
      {unfound}
      <NativeSelect
        label={t('lists.merge.into')}
        value={into?.uid ?? ''}
        onChange={(e) => {
          const chosen = options.find((o) => o.value === e.currentTarget.value)
          setInto(chosen?.value ? { uid: chosen.value, name: chosen.label } : undefined)
        }}
        data={[{ value: '', label: t('lists.merge.choose') }, ...options]}
      />
      <Button disabled={!into || unread || targets.isError} onClick={() => setConfirming(true)}>
        {t('lists.merge.continue')}
      </Button>
    </Stack>
  )
}

export function PayeeMerge({ uid, onClose }: { uid: string; onClose: () => void }) {
  const { t } = useTranslation()
  const from = usePayee(uid)
  return (
    <Modal opened onClose={onClose} title={t('lists.merge.payeeTitle')}>
      {/* A later read that fails is said beside the form, which keeps what was typed. */}
      {from.isError && (
        <ReadFailed message={listError(t, from.error)} onRetry={() => void from.refetch()} />
      )}
      {from.data ? (
        <Steps from={from.data} unread={from.isError} onClose={onClose} />
      ) : (
        !from.isError && <Loader aria-label={t('lists.loading')} />
      )}
    </Modal>
  )
}
