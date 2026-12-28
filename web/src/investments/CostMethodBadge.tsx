import { Badge, Tooltip } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { TOOLTIP_EVENTS } from '../app/iconButton'
import type { Holding } from './useInvestments'

/** Marks a holding whose cost is an average, not from its tax lots. */
export function CostMethodBadge({ method }: { method: Holding['costMethod'] }) {
  const { t } = useTranslation()
  if (method !== 'AVERAGE') return null
  return (
    <Tooltip
      label={t('investments.averageCostExplanation')}
      multiline
      w={260}
      events={TOOLTIP_EVENTS}
    >
      <Badge
        ml="xs"
        size="xs"
        variant="light"
        tabIndex={0}
        aria-label={t('investments.averageCostExplanation')}
      >
        {t('investments.averageCost')}
      </Badge>
    </Tooltip>
  )
}
