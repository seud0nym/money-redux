import { Text, Title } from '@mantine/core';
import { useTranslation } from 'react-i18next';

export function Accounts() {
  const { t } = useTranslation();
  return (
    <>
      <Title order={2}>{t('accounts.title')}</Title>
      <Text mt="sm">{t('accounts.empty')}</Text>
    </>
  );
}
