import { MantineProvider } from '@mantine/core'
import { render, screen } from '@testing-library/react'
import { I18nextProvider } from 'react-i18next'
import { vi } from 'vitest'
import { createI18n } from '../i18n'
import { PageErrorBoundary } from './PageErrorBoundary'

function Broken(): never {
  throw new Error('canary chunk failure')
}

it('shows a translated message with a reload button when a page fails to load', () => {
  vi.spyOn(console, 'error').mockImplementation(() => {})
  render(
    <MantineProvider env="test">
      <I18nextProvider i18n={createI18n('en-US')}>
        <PageErrorBoundary>
          <Broken />
        </PageErrorBoundary>
      </I18nextProvider>
    </MantineProvider>,
  )
  expect(screen.getByRole('alert')).toHaveTextContent('This page could not be loaded')
  expect(screen.getByRole('button', { name: 'Reload' })).toBeInTheDocument()
  expect(screen.queryByText(/canary chunk failure/)).not.toBeInTheDocument()
})
