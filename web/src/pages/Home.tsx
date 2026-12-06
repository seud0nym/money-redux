import { Text, Title } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { healthQuery } from '../api/queries';

export function Home() {
  const { t } = useTranslation();
  const health = useQuery(healthQuery);
  return (
    <>
      <Title order={2}>{t('home.title')}</Title>
      <Text mt="sm">{t('home.intro')}</Text>
      <Text mt="sm" c="dimmed" size="sm">
        {health.data
          ? t('home.server', { status: health.data.status, mode: health.data.mode })
          : health.isError
            ? t('home.serverUnavailable')
            : null}
      </Text>
    </>
  );
}
