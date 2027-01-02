import { Alert, Button, Group, Loader, Text } from '@mantine/core'
import { useState } from 'react'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { useSearchParams } from 'react-router-dom'
import { readFailure } from '../api/errors'
import { TXN_PARAM } from './place'
import type { Start } from './place'
import { isNotFound, useTxnPlace } from './useEntry'

interface AtTxnProps {
  /** The account whose list it is. */
  uid: string
  children: (start?: Start) => ReactNode
}

/**
 * A list of an account's transactions, given the one that the address names ({@link TXN_PARAM}) to
 * open at. That one's date is read first. Another in the address is a new list.
 */
export function AtTxn({ uid, children }: AtTxnProps) {
  const txn = useSearchParams()[0].get(TXN_PARAM)
  if (!txn) return children()
  return (
    <Placed key={`${uid} ${txn}`} uid={uid} txn={txn}>
      {children}
    </Placed>
  )
}

function Placed({ uid, txn, children }: AtTxnProps & { txn: string }) {
  const { t } = useTranslation()
  const { data, error, isPending, refetch } = useTxnPlace(txn)
  const missing = error ? isNotFound(error) : data?.accountUid !== uid
  // Kept from the first answer: the list opens once, however often the transaction is read.
  const [start, setStart] = useState<Start>()
  if (!start && !isPending) {
    if (missing) setStart('not-found')
    else if (data?.postedOn) {
      setStart({ uid: txn, date: data.postedOn, investment: data.kind === 'investment' })
    }
  }
  if (!start && error && !missing) {
    return (
      <Alert color="red">
        <Group justify="space-between">
          <Text size="sm">{readFailure(t, t('register.failed'), error)}</Text>
          <Button size="xs" variant="default" onClick={() => void refetch()}>
            {t('register.retry')}
          </Button>
        </Group>
      </Alert>
    )
  }
  if (!start) return <Loader aria-label={t('register.loading')} />
  return children(start)
}
