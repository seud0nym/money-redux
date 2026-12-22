import { ActionIcon, Group, Menu, Paper, Stack, Title } from '@mantine/core'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { PageErrorBoundary } from '../app/PageErrorBoundary'

/**
 * The frame every Home panel uses. The content is mounted only while the panel is open, so a
 * collapsed panel requests nothing; one that fails to draw leaves the other panels working.
 */
export function Panel({
  title,
  collapsed,
  onToggle,
  onHide,
  children,
}: {
  title: string
  collapsed: boolean
  onToggle: () => void
  onHide: () => void
  children: ReactNode
}) {
  const { t } = useTranslation()
  // Decorative glyphs, not user-facing text.
  const arrow = collapsed ? '\u25B8' : '\u25BE'
  const more = '\u22EF'
  return (
    <Paper withBorder p="md" component="section" aria-label={title}>
      <Stack gap="sm">
        <Group justify="space-between" wrap="nowrap">
          <Title order={2} size="h4">
            {title}
          </Title>
          <Group gap="xs" wrap="nowrap">
            <ActionIcon
              variant="subtle"
              aria-expanded={!collapsed}
              aria-label={t(collapsed ? 'home.expand' : 'home.collapse', { panel: title })}
              onClick={onToggle}
            >
              <span aria-hidden="true">{arrow}</span>
            </ActionIcon>
            {/* Kept shown once open, like the Customise popover on the page. */}
            <Menu position="bottom-end" hideDetached={false}>
              <Menu.Target>
                <ActionIcon variant="subtle" aria-label={t('home.options', { panel: title })}>
                  <span aria-hidden="true">{more}</span>
                </ActionIcon>
              </Menu.Target>
              <Menu.Dropdown>
                <Menu.Item onClick={onHide}>{t('home.hide')}</Menu.Item>
              </Menu.Dropdown>
            </Menu>
          </Group>
        </Group>
        {!collapsed && <PageErrorBoundary>{children}</PageErrorBoundary>}
      </Stack>
    </Paper>
  )
}
