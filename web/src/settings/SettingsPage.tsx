import {
  Alert,
  Group,
  Button,
  Loader,
  NativeSelect,
  NumberInput,
  Stack,
  Text,
  TextInput,
  Title,
} from '@mantine/core'
import { useState, type SyntheticEvent } from 'react'
import { useTranslation } from 'react-i18next'
import { ApiError, errorText } from '../api/errors'
import { BackupSettings } from '../book/BackupSettings'
import { SecuritySettings } from '../book/SecuritySettings'
import { PeopleSettings } from '../signin/PeopleSettings'
import { type UserSettings, useSaveSettings, useSettings } from './useSettings'

const FIELDS = ['locale', 'fyStartMonth', 'fyStartDay', 'firstDayOfWeek'] as const
type Field = (typeof FIELDS)[number]

/** A weekday name by locale; 2001-01-01 was a Monday, so ISO day 1 is Monday. */
function weekdayName(locale: string, isoDay: number): string {
  return new Intl.DateTimeFormat(locale, { weekday: 'long', timeZone: 'UTC' }).format(
    new Date(Date.UTC(2001, 0, isoDay)),
  )
}

function monthName(locale: string, month: number): string {
  return new Intl.DateTimeFormat(locale, { month: 'long', timeZone: 'UTC' }).format(
    new Date(Date.UTC(2001, month - 1, 1)),
  )
}

function Form({ initial }: { initial: UserSettings }) {
  const { t, i18n } = useTranslation()
  const save = useSaveSettings()
  const [locale, setLocale] = useState(initial.locale ?? '')
  const [month, setMonth] = useState(initial.fyStartMonth)
  const [day, setDay] = useState<number | string>(initial.fyStartDay)
  const [firstDay, setFirstDay] = useState(initial.firstDayOfWeek)
  const [saved, setSaved] = useState(false)

  // Month and weekday names follow the language the page is shown in.
  const ui = i18n.language
  const err = save.error
  const field = err instanceof ApiError && err.code === 'BAD_REQUEST' ? err.params.field : undefined
  const known = (FIELDS as readonly string[]).includes(field ?? '')
  const against = (f: Field) => (known && field === f && err ? errorText(t, err) : undefined)
  // A refusal that names no setting is shown above the form.
  const general = err && !known ? errorText(t, err) : undefined

  const submit = (event: SyntheticEvent) => {
    event.preventDefault()
    setSaved(false)
    save.mutate(
      {
        locale,
        fyStartMonth: month,
        // A blank day is sent as 0, which the server refuses against this field.
        fyStartDay: typeof day === 'number' ? day : 0,
        firstDayOfWeek: firstDay,
      },
      { onSuccess: () => setSaved(true) },
    )
  }

  return (
    <form onSubmit={submit} noValidate>
      <Stack gap="md" maw={420}>
        {general && <Alert color="red">{general}</Alert>}
        {saved && <Alert color="green">{t('settings.saved')}</Alert>}
        <TextInput
          label={t('settings.locale')}
          description={t('settings.localeHint')}
          value={locale}
          onChange={(e) => setLocale(e.currentTarget.value)}
          error={against('locale')}
        />
        <NativeSelect
          label={t('settings.fyStartMonth')}
          value={String(month)}
          onChange={(e) => setMonth(Number(e.currentTarget.value))}
          data={Array.from({ length: 12 }, (_, i) => ({
            value: String(i + 1),
            label: monthName(ui, i + 1),
          }))}
          error={against('fyStartMonth')}
        />
        <NumberInput
          label={t('settings.fyStartDay')}
          value={day}
          onChange={setDay}
          allowDecimal={false}
          allowNegative={false}
          error={against('fyStartDay')}
        />
        <NativeSelect
          label={t('settings.firstDayOfWeek')}
          value={String(firstDay)}
          onChange={(e) => setFirstDay(Number(e.currentTarget.value))}
          data={Array.from({ length: 7 }, (_, i) => ({
            value: String(i + 1),
            label: weekdayName(ui, i + 1),
          }))}
          error={against('firstDayOfWeek')}
        />
        <Button type="submit" loading={save.isPending}>
          {t('settings.save')}
        </Button>
      </Stack>
    </form>
  )
}

export function SettingsPage() {
  const { t } = useTranslation()
  const { data, isPending, error, refetch } = useSettings()
  return (
    <Stack gap="md">
      <Title order={1}>{t('settings.title')}</Title>
      {isPending ? (
        <Loader aria-label={t('settings.loading')} />
      ) : error || !data ? (
        <Alert color="red" title={t('settings.failed')}>
          <Group gap="sm">
            <Text>{errorText(t, error)}</Text>
            <Button variant="subtle" size="compact-sm" onClick={() => void refetch()}>
              {t('settings.retry')}
            </Button>
          </Group>
        </Alert>
      ) : (
        <Form initial={data} />
      )}
      <PeopleSettings />
      <SecuritySettings />
      <BackupSettings />
    </Stack>
  )
}
