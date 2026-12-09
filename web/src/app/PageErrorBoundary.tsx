import { Alert, Button, Stack } from '@mantine/core'
import { Component, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'

function Failed() {
  const { t } = useTranslation()
  return (
    <Alert color="red" role="alert">
      <Stack align="flex-start" gap="xs">
        {t('pageError.failed')}
        <Button size="xs" variant="default" onClick={() => window.location.reload()}>
          {t('pageError.reload')}
        </Button>
      </Stack>
    </Alert>
  )
}

/** Catches a page that fails to load (a lazy chunk that cannot be fetched), keeping the shell. */
export class PageErrorBoundary extends Component<{ children: ReactNode }, { failed: boolean }> {
  state = { failed: false }

  static getDerivedStateFromError() {
    return { failed: true }
  }

  render() {
    return this.state.failed ? <Failed /> : this.props.children
  }
}
