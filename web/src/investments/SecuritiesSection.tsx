import {
  Alert,
  Badge,
  Button,
  Group,
  Modal,
  Stack,
  Switch,
  Table,
  Text,
  Title,
} from '@mantine/core'
import { IconPencil, IconTrash } from '@tabler/icons-react'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { RowAction } from '../app/RowAction'
import { SecurityForm } from './SecurityForm'
import { useDeleteSecurity, useSecurities, type Security } from './useSecurities'

function DeleteConfirm({ security, onClose }: { security: Security; onClose: () => void }) {
  const { t } = useTranslation()
  const del = useDeleteSecurity()
  return (
    <Modal opened onClose={onClose} title={t('securities.deleteTitle', { name: security.name })}>
      <Stack>
        <Text>{t('securities.deleteBody')}</Text>
        {del.isError && (
          <Alert color="red" role="alert">
            {errorText(t, del.error)}
          </Alert>
        )}
        <Group justify="flex-end">
          <Button variant="default" onClick={onClose}>
            {t('securities.cancel')}
          </Button>
          <Button
            color="red"
            loading={del.isPending}
            onClick={() =>
              del.mutate({ uid: security.uid, version: security.version }, { onSuccess: onClose })
            }
          >
            {t('securities.confirmDelete')}
          </Button>
        </Group>
      </Stack>
    </Modal>
  )
}

/** The securities: a list with new, edit and delete (only for one with no history; others are hidden or closed). */
export function SecuritiesSection() {
  const { t } = useTranslation()
  const { data, isPending, isError, isFetching } = useSecurities()
  const [editing, setEditing] = useState<Security | 'new' | null>(null)
  const [deleting, setDeleting] = useState<Security | null>(null)
  const [showAll, setShowAll] = useState(false)

  const shown = (data ?? []).filter((s) => showAll || !(s.hidden || s.closed))
  return (
    <Stack gap="xs" component="section" aria-label={t('securities.title')}>
      <Group justify="space-between">
        <Title order={2} size="h4">
          {t('securities.title')}
        </Title>
        <Group>
          <Switch
            label={t('securities.showHidden')}
            checked={showAll}
            onChange={(e) => setShowAll(e.currentTarget.checked)}
          />
          <Button size="compact-md" onClick={() => setEditing('new')}>
            {t('securities.new')}
          </Button>
        </Group>
      </Group>
      {isError && <Alert color="red">{t('securities.failed')}</Alert>}
      {!isPending && !isError && shown.length === 0 && (
        <Text c="dimmed">{t('securities.empty')}</Text>
      )}
      {shown.length > 0 && (
        <Table>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t('securities.name')}</Table.Th>
              <Table.Th>{t('securities.symbol')}</Table.Th>
              <Table.Th>{t('securities.kind')}</Table.Th>
              <Table.Th>{t('securities.currency')}</Table.Th>
              <Table.Th />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {shown.map((s) => (
              <Table.Tr key={s.uid}>
                <Table.Td>
                  {s.name}
                  {s.hidden && (
                    <Badge ml="xs" variant="light" color="gray">
                      {t('securities.hiddenTag')}
                    </Badge>
                  )}
                  {s.closed && (
                    <Badge ml="xs" variant="light" color="gray">
                      {t('securities.closedTag')}
                    </Badge>
                  )}
                </Table.Td>
                <Table.Td>{s.symbol}</Table.Td>
                <Table.Td>{t(`securities.kinds.${s.kind}`, { defaultValue: s.kind })}</Table.Td>
                <Table.Td>{s.currencyCode}</Table.Td>
                <Table.Td>
                  <Group gap="xs" justify="flex-end" wrap="nowrap">
                    <RowAction
                      icon={IconPencil}
                      label={t('securities.editNamed', { name: s.name })}
                      title={t('securities.edit')}
                      // Not while the list is being read again: the row may be out of date.
                      disabled={isFetching}
                      onClick={() => setEditing(s)}
                    />
                    {!s.hasHistory && (
                      <RowAction
                        icon={IconTrash}
                        color="red"
                        label={t('securities.deleteNamed', { name: s.name })}
                        title={t('securities.delete')}
                        disabled={isFetching}
                        onClick={() => setDeleting(s)}
                      />
                    )}
                  </Group>
                </Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      )}
      {editing && (
        <SecurityForm
          key={editing === 'new' ? 'new' : editing.uid}
          security={editing === 'new' ? null : editing}
          onClose={() => setEditing(null)}
        />
      )}
      {deleting && <DeleteConfirm security={deleting} onClose={() => setDeleting(null)} />}
    </Stack>
  )
}
