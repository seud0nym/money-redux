import { Anchor, Stack, Text, Title } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { Link } from 'react-router-dom'

export function HomePage() {
  const { t } = useTranslation()
  return (
    <Stack>
      <Title order={1}>{t('home.title')}</Title>
      <Text>{t('home.intro')}</Text>
    </Stack>
  )
}

export function AboutPage() {
  const { t } = useTranslation()
  return (
    <Stack>
      <Title order={1}>{t('about.title')}</Title>
      <Text>{t('about.body')}</Text>
    </Stack>
  )
}

export function NotFoundPage() {
  const { t } = useTranslation()
  return (
    <Stack>
      <Title order={1}>{t('notFound.title')}</Title>
      <Anchor component={Link} to="/">
        {t('notFound.back')}
      </Anchor>
    </Stack>
  )
}
