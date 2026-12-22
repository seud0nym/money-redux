import {
  Alert,
  Anchor,
  Button,
  Code,
  Group,
  Loader,
  Stack,
  Table,
  Text,
  Title,
} from '@mantine/core'
import { useClipboard } from '@mantine/hooks'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { errorText } from '../api/errors'
import { useFormatLocale } from '../settings/FormatSettings'
import { detailsText, formatTimestamp, known } from './details'
import { useAbout, type About } from './useAbout'
import { webCommit } from './webCommit'

const REPOSITORY = 'https://github.com/seud0nym/money-redux'

/** The server has been updated since this window loaded the page's code. */
function StaleNotice() {
  const { t } = useTranslation()
  return (
    <Alert color="yellow" role="status">
      <Stack align="flex-start" gap="xs">
        {t('about.stale')}
        <Button size="xs" variant="default" onClick={() => window.location.reload()}>
          {t('pageError.reload')}
        </Button>
      </Stack>
    </Alert>
  )
}

function CopyDetails({ text }: { text: string }) {
  const { t } = useTranslation()
  const clipboard = useClipboard()
  return (
    <Stack align="flex-start" gap="xs">
      <Button variant="default" onClick={() => clipboard.copy(text)}>
        {clipboard.copied ? t('about.copied') : t('about.copy')}
      </Button>
      {/* No clipboard, as on plain HTTP from the LAN: show the text to select by hand. */}
      {clipboard.error && (
        <>
          <Alert color="red" role="alert">
            {t('about.copyFailed')}
          </Alert>
          <Code block>{text}</Code>
        </>
      )}
    </Stack>
  )
}

function Details({ about }: { about: About }) {
  const { t } = useTranslation()
  const locale = useFormatLocale()
  const bundle = webCommit()
  const server = known(about.commit)
  const unknown = t('about.unknown')
  const rows: [string, ReactNode][] = [
    [t('about.version'), known(about.version) ?? unknown],
    [
      t('about.commit'),
      server ? (
        <Code key="commit" title={server}>
          {about.commitShort}
        </Code>
      ) : (
        unknown
      ),
    ],
    [t('about.commitDate'), formatTimestamp(about.commitTime, locale) ?? unknown],
    [t('about.buildDate'), formatTimestamp(about.buildTime, locale) ?? unknown],
    [t('about.mode'), t(`about.modes.${about.mode}`)],
    [t('about.schema'), about.schemaVersion ?? unknown],
    [t('about.sqlite'), about.sqliteVersion],
    [t('about.java'), about.javaVersion],
  ]
  return (
    <>
      {bundle && server && bundle !== server && <StaleNotice />}
      {about.dirty && <Text c="orange">{t('about.dirty')}</Text>}
      <Table w="auto">
        <Table.Tbody>
          {rows.map(([label, value]) => (
            <Table.Tr key={label}>
              <Table.Th scope="row">{label}</Table.Th>
              <Table.Td>{value}</Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>
      <CopyDetails text={detailsText(about, bundle)} />
    </>
  )
}

export function AboutPage() {
  const { t } = useTranslation()
  const { data, error } = useAbout()
  return (
    <Stack>
      <Title order={1}>{t('about.title')}</Title>
      <Text>{t('about.body')}</Text>
      {data ? (
        <Details about={data} />
      ) : error ? (
        <Alert color="red" role="alert">
          {errorText(t, error)}
        </Alert>
      ) : (
        <Loader aria-label={t('about.loading')} />
      )}
      <Group>
        <Anchor href={REPOSITORY} target="_blank" rel="noreferrer">
          {t('about.source')}
        </Anchor>
        <Anchor href={`${REPOSITORY}/blob/main/LICENSE`} target="_blank" rel="noreferrer">
          {t('about.licence')}
        </Anchor>
      </Group>
    </Stack>
  )
}
