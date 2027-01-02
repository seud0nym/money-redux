import {
  Alert,
  Button,
  CloseButton,
  Group,
  Loader,
  Modal,
  NativeSelect,
  Stack,
  Text,
  Textarea,
  TextInput,
} from '@mantine/core'
import { useRef, useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError } from '../api/errors'
import { listError } from './listError'
import {
  type CategoryItem,
  type PayeeDetail,
  useAllCategories,
  usePayee,
  useSavePayee,
} from './useLists'

const MATCH_TYPES = ['contains', 'exact', 'starts_with', 'ends_with', 'regex'] as const

function Form({
  payee,
  categories,
  onClose,
}: {
  payee: PayeeDetail
  categories: CategoryItem[]
  onClose: () => void
}) {
  const { t } = useTranslation()
  const save = useSavePayee()
  // The version the form was filled from, whatever is read again while it is open.
  const [version] = useState(payee.version)
  const [name, setName] = useState(payee.name ?? '')
  const [category, setCategory] = useState(payee.defaultCategoryUid ?? '')
  const [notes, setNotes] = useState(payee.notes ?? '')
  // A key per row, so removing one does not hand its input to the next.
  const [aliases, setAliases] = useState(() =>
    (payee.aliases ?? []).map((a, key) => ({ ...a, key })),
  )
  const nextKey = useRef(aliases.length)
  const [checked, setChecked] = useState(false)

  const field = save.error instanceof ApiError ? save.error.params.field : undefined
  const used = save.error instanceof ApiError && save.error.code === 'CONFLICT'
  const blank = (value: string) => (checked && !value.trim() ? t('lists.required') : undefined)
  const aliasError = (i: number) =>
    field === `aliases[${i}].pattern`
      ? used
        ? t('lists.payees.aliasUsed')
        : listError(t, save.error)
      : undefined
  const onAlias = !!field && aliases.some((_, i) => field === `aliases[${i}].pattern`)

  const change = (key: number, value: { matchType?: string; pattern?: string }) => {
    save.reset()
    setAliases((all) => all.map((a) => (a.key === key ? { ...a, ...value } : a)))
  }

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    setChecked(true)
    if (!name.trim() || aliases.some((a) => !(a.pattern ?? '').trim())) return
    save.mutate(
      {
        uid: payee.uid ?? '',
        version,
        body: {
          name: name.trim(),
          hidden: payee.hidden,
          defaultCategoryUid: category || null,
          notes: notes.trim() ? notes : null,
          aliases: aliases.map((a) => ({
            matchType: a.matchType,
            pattern: (a.pattern ?? '').trim(),
            priority: a.priority,
          })),
        },
      },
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
          error={blank(name)}
        />
        <NativeSelect
          label={t('lists.payees.defaultCategory')}
          value={category}
          onChange={(e) => setCategory(e.currentTarget.value)}
          data={[
            { value: '', label: t('lists.payees.noCategory') },
            // By kind: an income and an expense category may share a path.
            ...(['expense', 'income'] as const).map((kind) => ({
              group: t(`register.category.kinds.${kind}`),
              items: categories
                .filter((c) => c.kind === kind)
                .map((c) => ({
                  value: c.uid ?? '',
                  label: (c.path ?? []).join(t('register.pathSeparator')),
                })),
            })),
          ]}
        />
        <Textarea
          label={t('lists.payees.notes')}
          value={notes}
          onChange={(e) => setNotes(e.currentTarget.value)}
          autosize
          minRows={2}
        />
        <Text fw={500} size="sm">
          {t('lists.payees.aliases')}
        </Text>
        {aliases.map((a, i) => (
          <Group key={a.key} align="flex-start" wrap="nowrap">
            <NativeSelect
              aria-label={t('lists.payees.matchType', { number: i + 1 })}
              value={a.matchType}
              onChange={(e) => change(a.key, { matchType: e.currentTarget.value })}
              data={MATCH_TYPES.map((m) => ({ value: m, label: t(`lists.payees.match.${m}`) }))}
            />
            <TextInput
              flex={1}
              aria-label={t('lists.payees.alias', { number: i + 1 })}
              value={a.pattern ?? ''}
              onChange={(e) => change(a.key, { pattern: e.currentTarget.value })}
              error={blank(a.pattern ?? '') ?? aliasError(i)}
            />
            <CloseButton
              aria-label={t('lists.payees.removeAlias', { number: i + 1 })}
              onClick={() => {
                save.reset()
                setAliases((all) => all.filter((x) => x.key !== a.key))
              }}
            />
          </Group>
        ))}
        <Button
          variant="default"
          onClick={() =>
            setAliases((all) => [
              ...all,
              { key: nextKey.current++, matchType: 'contains', pattern: '', priority: 0 },
            ])
          }
        >
          {t('lists.payees.addAlias')}
        </Button>
        {save.isError && !onAlias && (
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

export function PayeeForm({ uid, onClose }: { uid: string; onClose: () => void }) {
  const { t } = useTranslation()
  const payee = usePayee(uid)
  const categories = useAllCategories('', true)
  const failed = payee.error ?? categories.error
  return (
    <Modal opened onClose={onClose} title={t('lists.payees.editTitle')} size="lg">
      {/* A later read that fails is said beside the form, which keeps what was typed. */}
      {failed && (
        <Alert color="red" role="alert" mb="sm">
          {listError(t, failed)}
        </Alert>
      )}
      {payee.data && categories.data ? (
        <Form payee={payee.data} categories={categories.data} onClose={onClose} />
      ) : (
        !failed && <Loader aria-label={t('lists.loading')} />
      )}
    </Modal>
  )
}
