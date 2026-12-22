import { Alert, Button, Group, Popover, SimpleGrid, Stack, Switch, Title } from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { AllocationPanel } from './AllocationPanel'
import { BillsPanel } from './BillsPanel'
import { FavouritesPanel } from './FavouritesPanel'
import { ForecastPanel } from './ForecastPanel'
import { Panel } from './Panel'
import { PerformancePanel } from './PerformancePanel'
import { readPanelChoice, savePanelChoice, type PanelChoice } from './panelChoice'
import { SpendingPanel } from './SpendingPanel'

// In the order of the spec (issue 262), which is the order of a narrow window.
const PANELS = [
  { id: 'favourites', title: 'home.favourites.title', Content: FavouritesPanel },
  { id: 'bills', title: 'home.bills.title', Content: BillsPanel },
  { id: 'forecast', title: 'home.forecast.title', Content: ForecastPanel },
  { id: 'spending', title: 'home.spending.title', Content: SpendingPanel },
  { id: 'allocation', title: 'home.allocation.title', Content: AllocationPanel },
  { id: 'performance', title: 'home.performance.title', Content: PerformancePanel },
]

// A wide window reads down the left column, then the right, so the markup order stays the same.
const HALF = Math.ceil(PANELS.length / 2)
const COLUMNS = [PANELS.slice(0, HALF), PANELS.slice(HALF)]

export function HomePage() {
  const { t } = useTranslation()
  const [read] = useState(() => readPanelChoice())
  const [choice, setChoice] = useState(read.choice)
  const [notKept, setNotKept] = useState(read.failed)

  function set(list: keyof PanelChoice, id: string, on: boolean) {
    const others = choice[list].filter((other) => other !== id)
    const next = { ...choice, [list]: on ? [...others, id] : others }
    setChoice(next)
    if (!savePanelChoice(next)) setNotKept(true)
  }

  // A column with every panel hidden takes no space.
  const columns = COLUMNS.map((column, side) => ({
    side,
    panels: column.filter((p) => !choice.hidden.includes(p.id)),
  })).filter((column) => column.panels.length > 0)

  return (
    <Stack>
      <Group justify="space-between">
        <Title order={1}>{t('home.title')}</Title>
        {/* Kept shown once open: detach detection can hide it as the page reflows under it. */}
        <Popover position="bottom-end" trapFocus hideDetached={false}>
          <Popover.Target>
            <Button variant="default">{t('home.customise')}</Button>
          </Popover.Target>
          <Popover.Dropdown>
            <Stack gap="xs">
              {PANELS.map((p) => (
                <Switch
                  key={p.id}
                  label={t(p.title)}
                  checked={!choice.hidden.includes(p.id)}
                  onChange={(e) => set('hidden', p.id, !e.currentTarget.checked)}
                />
              ))}
            </Stack>
          </Popover.Dropdown>
        </Popover>
      </Group>
      {notKept && <Alert color="yellow">{t('home.notRemembered')}</Alert>}
      <SimpleGrid cols={{ base: 1, md: 2 }} style={{ alignItems: 'start' }}>
        {columns.map((column) => (
          <Stack key={column.side}>
            {column.panels.map(({ id, title, Content }) => (
              <Panel
                key={id}
                title={t(title)}
                collapsed={choice.collapsed.includes(id)}
                onToggle={() => set('collapsed', id, !choice.collapsed.includes(id))}
                onHide={() => set('hidden', id, true)}
              >
                <Content />
              </Panel>
            ))}
          </Stack>
        ))}
      </SimpleGrid>
    </Stack>
  )
}
