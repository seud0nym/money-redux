import {
  ActionIcon,
  Alert,
  Button,
  Group,
  Loader,
  Popover,
  SimpleGrid,
  Stack,
  Switch,
  Title,
} from '@mantine/core'
import { useLayoutEffect, useRef } from 'react'
import { useTranslation } from 'react-i18next'
import { AllocationPanel } from './AllocationPanel'
import { BillsPanel } from './BillsPanel'
import { FavouritesPanel } from './FavouritesPanel'
import { ForecastPanel } from './ForecastPanel'
import { Panel } from './Panel'
import { PerformancePanel } from './PerformancePanel'
import { arrange, move, type HomePanel } from './panelChoice'
import { SpendingPanel } from './SpendingPanel'
import { usePanelChoice } from './usePanelChoice'

// The default order is that of the spec (issue 262). The order is also that of a narrow window.
const PANELS = [
  { id: 'favourites', title: 'home.favourites.title', Content: FavouritesPanel },
  { id: 'bills', title: 'home.bills.title', Content: BillsPanel },
  { id: 'forecast', title: 'home.forecast.title', Content: ForecastPanel },
  { id: 'spending', title: 'home.spending.title', Content: SpendingPanel },
  { id: 'allocation', title: 'home.allocation.title', Content: AllocationPanel },
  { id: 'performance', title: 'home.performance.title', Content: PerformancePanel },
]
const IDS = PANELS.map((p) => p.id)
const BY_ID = new Map(PANELS.map((p) => [p.id, p]))
// Decorative glyphs, not user-facing text.
const UP = '\u2191'
const DOWN = '\u2193'

export function HomePage() {
  const { t } = useTranslation()
  const choice = usePanelChoice()
  const panels = arrange(choice.panels, IDS)

  // A reorder moves elements in the page, which can drop focus: give it back to the button used.
  const pressed = useRef<HTMLElement | null>(null)
  useLayoutEffect(() => {
    pressed.current?.focus()
    pressed.current = null
  })

  function change(id: string, over: Partial<HomePanel>) {
    choice.set(panels.map((p) => (p.id === id ? { ...p, ...over } : p)))
  }

  function moveButton(id: string, by: -1 | 1, atEnd: boolean, label: string) {
    return (
      <ActionIcon
        variant="subtle"
        aria-label={label}
        // Not disabled, which would drop focus as the panel arrives at the end.
        aria-disabled={atEnd || undefined}
        data-disabled={atEnd || undefined}
        onClick={(e) => {
          if (atEnd) return
          pressed.current = e.currentTarget
          choice.set(move(panels, id, by))
        }}
      >
        <span aria-hidden="true">{by < 0 ? UP : DOWN}</span>
      </ActionIcon>
    )
  }

  // A wide window reads down the left column, then the right, so the markup order stays the same.
  // A column with every panel hidden takes no space.
  const half = Math.ceil(panels.length / 2)
  const columns = [panels.slice(0, half), panels.slice(half)]
    .map((column, side) => ({ side, panels: column.filter((p) => !p.hidden) }))
    .filter((column) => column.panels.length > 0)

  if (choice.pending) {
    return (
      <Stack>
        <Title order={1}>{t('home.title')}</Title>
        <Loader aria-label={t('home.loading')} />
      </Stack>
    )
  }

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
              {panels.map(({ id, hidden }, i) => {
                const panel = t(BY_ID.get(id)!.title)
                return (
                  <Group key={id} justify="space-between" wrap="nowrap">
                    <Switch
                      label={panel}
                      checked={!hidden}
                      onChange={(e) => change(id, { hidden: !e.currentTarget.checked })}
                    />
                    <Group gap={4} wrap="nowrap">
                      {moveButton(id, -1, i === 0, t('home.moveUp', { panel }))}
                      {moveButton(id, 1, i === panels.length - 1, t('home.moveDown', { panel }))}
                    </Group>
                  </Group>
                )
              })}
            </Stack>
          </Popover.Dropdown>
        </Popover>
      </Group>
      {choice.readFailed && <Alert color="yellow">{t('home.notLoaded')}</Alert>}
      {choice.saveFailed && <Alert color="yellow">{t('home.notSaved')}</Alert>}
      <SimpleGrid cols={{ base: 1, md: 2 }} style={{ alignItems: 'start' }}>
        {columns.map((column) => (
          <Stack key={column.side}>
            {column.panels.map(({ id, collapsed }) => {
              const { title, Content } = BY_ID.get(id)!
              return (
                <Panel
                  key={id}
                  title={t(title)}
                  collapsed={collapsed}
                  onToggle={() => change(id, { collapsed: !collapsed })}
                  onHide={() => change(id, { hidden: true })}
                >
                  <Content />
                </Panel>
              )
            })}
          </Stack>
        ))}
      </SimpleGrid>
    </Stack>
  )
}
