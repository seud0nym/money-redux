import { Alert, Button, Group, Modal, Stack, Text } from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { ReconciledQuestion, reconciledChange } from '../register/reconciled'
import type { ReconciledChange } from '../register/reconciled'
import type { AccountSummary } from '../register/pickers'
import { dateFormatter } from '../lib/date'
import { useFormatLocale } from '../settings/FormatSettings'
import { statementError } from './errors'
import type { StatementSummary } from './statement'
import { useRemoveStatement } from './useStatements'

/** Asks before discarding an unfinished statement or undoing a finished one, saying what that does. */
export function RemoveStatement({
  statement,
  accountUid,
  accounts,
  onClose,
  onRemoved,
}: {
  statement: StatementSummary
  accountUid: string
  accounts: AccountSummary[]
  onClose: () => void
  onRemoved: () => void
}) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const remove = useRemoveStatement(accountUid)
  const [reconciled, setReconciled] = useState<ReconciledChange>()
  const done = statement.status === 'done'
  const kind = done ? 'undo' : 'discard'
  const date = dateFormatter(locale)(statement.statementOn ?? '')

  function confirm() {
    // Not mutate's callbacks: the screen that asked can be gone before they would run.
    remove
      .mutateAsync({
        uid: statement.uid ?? '',
        version: statement.version,
        confirmReconciled: reconciled?.confirm,
      })
      .then(onRemoved, (err) => setReconciled(reconciledChange(err)))
  }

  return (
    <Modal
      opened
      onClose={() => {
        if (!remove.isPending) onClose()
      }}
      title={t(`reconcile.${kind}.title`)}
      closeButtonProps={{ 'aria-label': t('register.entry.close') }}
    >
      <Stack>
        {reconciled ? (
          <ReconciledQuestion change={reconciled} accounts={accounts} />
        ) : (
          <Text size="sm">{t(`reconcile.${kind}.body`, { date })}</Text>
        )}
        {remove.isError && !reconciled && (
          <Alert color="red">{statementError(t, remove.error)}</Alert>
        )}
        <Group justify="end">
          {/* Each question takes focus, so that a second Enter does not answer it. */}
          <Button
            key={reconciled?.confirm ?? 'first'}
            variant="default"
            autoFocus
            data-autofocus
            onClick={onClose}
          >
            {t('register.entry.cancel')}
          </Button>
          <Button color="red" loading={remove.isPending} onClick={confirm}>
            {t(`reconcile.${kind}.confirm`)}
          </Button>
        </Group>
      </Stack>
    </Modal>
  )
}
