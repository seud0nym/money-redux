import { Alert, Button, Loader, Modal, NativeSelect, Stack, TextInput } from '@mantine/core'
import { useDebouncedValue } from '@mantine/hooks'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { listError } from './listError'
import { MergeConfirm } from './MergeConfirm'
import { type PayeeDetail, useMergePayee, useMergeTargets, usePayee } from './useLists'

function Steps({ from, onClose }: { from: PayeeDetail; onClose: () => void }) {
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

  if (confirming && into) {
    return (
      <MergeConfirm
        from={from.name ?? ''}
        into={into.name}
        error={merge.isError ? listError(t, merge.error) : undefined}
        pending={merge.isPending}
        onCancel={onClose}
        onConfirm={() =>
          merge.mutate({ uid: from.uid ?? '', version, intoUid: into.uid }, { onSuccess: onClose })
        }
      />
    )
  }
  return (
    <Stack>
      <TextInput
        label={t('lists.merge.findPayee')}
        value={search}
        onChange={(e) => setSearch(e.currentTarget.value)}
      />
      {targets.isError && <Alert color="red">{t('lists.payees.failed')}</Alert>}
      <NativeSelect
        label={t('lists.merge.into')}
        value={into?.uid ?? ''}
        onChange={(e) => {
          const chosen = options.find((o) => o.value === e.currentTarget.value)
          setInto(chosen?.value ? { uid: chosen.value, name: chosen.label } : undefined)
        }}
        data={[{ value: '', label: t('lists.merge.choose') }, ...options]}
      />
      <Button disabled={!into} onClick={() => setConfirming(true)}>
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
        <Alert color="red" role="alert" mb="sm">
          {listError(t, from.error)}
        </Alert>
      )}
      {from.data ? (
        <Steps from={from.data} onClose={onClose} />
      ) : (
        !from.isError && <Loader aria-label={t('lists.loading')} />
      )}
    </Modal>
  )
}
