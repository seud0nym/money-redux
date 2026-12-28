import { Loader, MantineProvider } from '@mantine/core'
import '@mantine/core/styles.css'
import { Suspense, lazy, useEffect } from 'react'
import { useTranslation } from 'react-i18next'
import { Route, Routes } from 'react-router-dom'
import { AboutPage } from '../about/AboutPage'
import { PageErrorBoundary } from './PageErrorBoundary'
import { Shell } from './Shell'
import { AccountPage } from '../accounts/AccountPage'
import { AccountScreen } from '../accounts/AccountForm'
import { AccountsPage } from '../accounts/AccountsPage'
import { BookGate } from '../book/BookGate'
import { HomePage } from '../home/HomePage'
import { InvestmentsPage } from '../investments/InvestmentsPage'
import { ImportPage } from '../importer/ImportPage'
import { CategoriesPage } from '../lists/CategoriesPage'
import { PayeesPage } from '../lists/PayeesPage'
import { ReconcilePage } from '../reconcile/ReconcilePage'
import { AwaitFormatSettings, FormatSettingsProvider } from '../settings/FormatSettings'
import { SettingsPage } from '../settings/SettingsPage'
import { SignInGate } from '../signin/SignInGate'
import { NotFoundPage } from './pages'
import { cssVariables, theme } from './theme'

// The forecast chart brings in ECharts, so the bills page loads when it is first opened.
const BillsPage = lazy(() => import('../bills/BillsPage').then((m) => ({ default: m.BillsPage })))

const BillScreen = lazy(() => import('../bills/BillForm').then((m) => ({ default: m.BillScreen })))

export function App({ stillUnlocked }: { stillUnlocked?: boolean }) {
  const { t } = useTranslation()

  // The window's title. index.html holds the English name, shown until this runs.
  useEffect(() => {
    document.title = t('app.name')
  }, [t])

  return (
    <MantineProvider theme={theme} cssVariablesResolver={cssVariables} defaultColorScheme="auto">
      <SignInGate>
        <BookGate stillUnlocked={stillUnlocked}>
          {/* Inside the gate: the user's settings are book data, fetched afresh at each unlock. */}
          <FormatSettingsProvider>
            <Routes>
              <Route element={<Shell />}>
                <Route index element={<HomePage />} />
                <Route path="accounts" element={<AccountsPage />} />
                <Route
                  path="accounts/new"
                  element={
                    <AwaitFormatSettings>
                      <AccountScreen />
                    </AwaitFormatSettings>
                  }
                />
                <Route
                  path="accounts/:uid/edit"
                  element={
                    <AwaitFormatSettings>
                      <AccountScreen />
                    </AwaitFormatSettings>
                  }
                />
                <Route
                  path="accounts/:uid"
                  element={
                    <AwaitFormatSettings>
                      <AccountPage />
                    </AwaitFormatSettings>
                  }
                />
                <Route
                  path="accounts/:uid/cash"
                  element={
                    <AwaitFormatSettings>
                      <AccountPage view="cash" />
                    </AwaitFormatSettings>
                  }
                />
                <Route
                  path="accounts/:uid/cash/:cashUid"
                  element={
                    <AwaitFormatSettings>
                      <AccountPage view="cash" />
                    </AwaitFormatSettings>
                  }
                />
                <Route
                  path="accounts/:uid/holdings"
                  element={
                    <AwaitFormatSettings>
                      <AccountPage view="holdings" />
                    </AwaitFormatSettings>
                  }
                />
                <Route
                  path="accounts/:uid/reconcile"
                  element={
                    <AwaitFormatSettings>
                      <ReconcilePage />
                    </AwaitFormatSettings>
                  }
                />
                <Route
                  path="bills"
                  element={
                    <PageErrorBoundary>
                      <Suspense fallback={<Loader />}>
                        <BillsPage />
                      </Suspense>
                    </PageErrorBoundary>
                  }
                />
                <Route
                  path="bills/new"
                  element={
                    <AwaitFormatSettings>
                      <PageErrorBoundary>
                        <Suspense fallback={<Loader />}>
                          <BillScreen />
                        </Suspense>
                      </PageErrorBoundary>
                    </AwaitFormatSettings>
                  }
                />
                <Route
                  path="bills/:uid/edit"
                  element={
                    <AwaitFormatSettings>
                      <PageErrorBoundary>
                        <Suspense fallback={<Loader />}>
                          <BillScreen />
                        </Suspense>
                      </PageErrorBoundary>
                    </AwaitFormatSettings>
                  }
                />
                <Route
                  path="investments"
                  element={
                    <AwaitFormatSettings>
                      <InvestmentsPage />
                    </AwaitFormatSettings>
                  }
                />
                <Route path="payees" element={<PayeesPage />} />
                <Route path="categories" element={<CategoriesPage />} />
                <Route path="import" element={<ImportPage />} />
                <Route path="settings" element={<SettingsPage />} />
                <Route
                  path="about"
                  element={
                    <PageErrorBoundary>
                      <AboutPage />
                    </PageErrorBoundary>
                  }
                />
                <Route path="*" element={<NotFoundPage />} />
              </Route>
            </Routes>
          </FormatSettingsProvider>
        </BookGate>
      </SignInGate>
    </MantineProvider>
  )
}
