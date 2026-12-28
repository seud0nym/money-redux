import { Alert, Button, Group, Modal, Stack } from '@mantine/core'
import { Fragment, useState } from 'react'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import type { EntryContext } from './draft'
import type { Mark } from './mark'
import type { AccountSummary } from './pickers'
import { reconciledChange, ReconciledModal } from './reconciled'
import type { ReconciledChange } from './reconciled'
import { isStale, useMarkTxn, useRefresh } from './useEntry'
import type { Marking } from './useEntry'
import type { RegisterRow } from './useRegister'

/**
 * Marks transactions as cleared, void or neither. A reconciled one is changed only once the user has
 * agreed; a failure is told in a dialog.
 *
 * @param onMarked called with the uid of a transaction marked
 * @returns the function that marks a row, whether it can do so yet: not until the account is
 *     read, nor while another is being marked, and the dialogs to put on the page
 */
export function useMarkAs(
  ctx: EntryContext | undefined,
  accounts: AccountSummary[],
  onMarked: (uid: string) => void,
): [mark: (row: RegisterRow, mark: Mark) => void, canMark: boolean, dialogs: ReactNode] {
  const { t } = useTranslation()
  const save = useMarkTxn()
  const refresh = useRefresh()
  const [asking, setAsking] = useState<{ marking: Marking; change: ReconciledChange }>()
  const [error, setError] = useState<unknown>()

  function send(marking: Marking) {
    save.mutate(marking, {
      onSuccess: () => {
        setAsking(undefined)
        onMarked(marking.uid)
      },
      onError: (err) => {
        const change = reconciledChange(err)
        setAsking(change && { marking, change })
        if (!change) setError(err)
      },
    })
  }

  const canMark = ctx !== undefined && !save.isPending

  function mark(row: RegisterRow, as: Mark) {
    if (!ctx || !row.uid || !canMark) return
    send({ uid: row.uid, version: row.version, mark: as, ctx })
  }

  function reload() {
    refresh()
    setError(undefined)
  }

  return [
    mark,
    canMark,
    <Fragment key="mark">
      <ReconciledModal
        change={asking?.change}
        accounts={accounts}
        pending={save.isPending}
        onCancel={() => setAsking(undefined)}
        onConfirm={() =>
          asking && send({ ...asking.marking, confirmReconciled: asking.change.confirm })
        }
      />
      <Modal
        opened={error !== undefined}
        onClose={() => setError(undefined)}
        title={t('register.menu.markFailed')}
        closeButtonProps={{ 'aria-label': t('register.entry.close') }}
      >
        <Stack>
          <Alert color="red">{errorText(t, error)}</Alert>
          <Group justify="end">
            <Button variant="default" onClick={() => setError(undefined)}>
              {t('register.entry.cancel')}
            </Button>
            {isStale(error) && (
              <Button onClick={reload} data-autofocus>
                {t('register.entry.reload')}
              </Button>
            )}
          </Group>
        </Stack>
      </Modal>
    </Fragment>,
  ]
}
