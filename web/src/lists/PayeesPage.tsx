import { Alert, Badge, Button, Loader, Stack, Table, Text } from '@mantine/core'
import { useDebouncedValue } from '@mantine/hooks'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { LetterBar } from './LetterBar'
import { listError } from './listError'
import { ListHeader } from './ListHeader'
import { PayeeForm } from './PayeeForm'
import { PayeeMerge } from './PayeeMerge'
import { RowActions } from './RowActions'
import { type PayeeItem, useHidePayee, usePayeeLetters, usePayeePages } from './useLists'

export function PayeesPage() {
  const { t } = useTranslation()
  const [search, setSearch] = useState('')
  const [showHidden, setShowHidden] = useState(false)
  const [query] = useDebouncedValue(search.trim(), 200)
  const letters = usePayeeLetters(showHidden)
  // The letter, not its place in the list: a hide, rename or merge moves the place.
  // Each press is its own jump, so pressing a letter again drops the earlier pages loaded since.
  const [{ letter, jump }, setJump] = useState<{ letter: string | null; jump: number }>({
    letter: null,
    jump: 0,
  })
  // A search has its own order, so the letters are put away while one is typed or shown.
  const searching = search.trim() !== '' || query !== ''
  const start = query ? 0 : (letters.data?.find((l) => l.letter === letter)?.offset ?? 0)
  const payees = usePayeePages(query, showHidden, start, jump)
  const hide = useHidePayee()
  const [editing, setEditing] = useState<PayeeItem | null>(null)
  const [merging, setMerging] = useState<PayeeItem | null>(null)
  const shown = payees.data?.pages.flat() ?? []

  return (
    <Stack>
      <ListHeader
        title={t('lists.payees.title')}
        search={search}
        onSearch={setSearch}
        showHidden={showHidden}
        onShowHidden={setShowHidden}
      />
      {!searching && letters.data && !letters.isError && (
        <LetterBar
          letters={letters.data}
          selected={letter}
          onSelect={(chosen) => setJump({ letter: chosen, jump: jump + 1 })}
        />
      )}
      {!searching && letters.isError && (
        <Alert color="red">{t('lists.payees.lettersFailed')}</Alert>
      )}
      {payees.isPending && <Loader aria-label={t('lists.loading')} />}
      {payees.isError && <Alert color="red">{t('lists.payees.failed')}</Alert>}
      {hide.isError && (
        <Alert color="red" role="alert">
          {listError(t, hide.error)}
        </Alert>
      )}
      {payees.isSuccess && shown.length === 0 && <Text c="dimmed">{t('lists.payees.empty')}</Text>}
      {payees.hasPreviousPage && !payees.isPlaceholderData && (
        <Button
          variant="default"
          loading={payees.isFetchingPreviousPage}
          onClick={() => void payees.fetchPreviousPage()}
        >
          {t('lists.payees.showEarlier')}
        </Button>
      )}
      {shown.length > 0 && (
        <Table>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t('lists.name')}</Table.Th>
              <Table.Th />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {shown.map((p) => (
              <Table.Tr key={p.uid}>
                <Table.Td>
                  {p.name}
                  {p.hidden && (
                    <Badge ml="xs" variant="light" color="gray">
                      {t('lists.hiddenTag')}
                    </Badge>
                  )}
                  {p.matchedAlias && (
                    <Text span c="dimmed" ml="xs">
                      {t('lists.payees.matched', { alias: p.matchedAlias })}
                    </Text>
                  )}
                </Table.Td>
                <Table.Td>
                  <RowActions
                    name={p.name ?? ''}
                    hidden={p.hidden}
                    disabled={hide.isPending}
                    onEdit={() => setEditing(p)}
                    onHide={() => hide.mutate({ uid: p.uid ?? '', hidden: !p.hidden })}
                    onMerge={() => setMerging(p)}
                  />
                </Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      )}
      {payees.hasNextPage && !payees.isPlaceholderData && (
        <Button
          variant="default"
          loading={payees.isFetchingNextPage}
          onClick={() => void payees.fetchNextPage()}
        >
          {t('lists.showMore')}
        </Button>
      )}
      {editing && <PayeeForm uid={editing.uid ?? ''} onClose={() => setEditing(null)} />}
      {merging && <PayeeMerge uid={merging.uid ?? ''} onClose={() => setMerging(null)} />}
    </Stack>
  )
}
