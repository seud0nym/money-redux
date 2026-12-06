import { Group, SegmentedControl, useComputedColorScheme, useMantineColorScheme } from '@mantine/core';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import logoDark from '../../../docs/brand/logo-dark.svg';
import logoLight from '../../../docs/brand/logo-light.svg';

export function Header() {
  const { t } = useTranslation();
  const { colorScheme, setColorScheme } = useMantineColorScheme();
  const computed = useComputedColorScheme('light');

  return (
    <Group h="100%" px="md" justify="space-between">
      <Link to="/" aria-label={t('app.name')}>
        <img src={computed === 'dark' ? logoDark : logoLight} alt={t('app.logoAlt')} height={36} />
      </Link>
      <SegmentedControl
        size="xs"
        aria-label={t('theme.label')}
        value={colorScheme}
        onChange={(value) => setColorScheme(value as 'auto' | 'light' | 'dark')}
        data={[
          { value: 'auto', label: t('theme.auto') },
          { value: 'light', label: t('theme.light') },
          { value: 'dark', label: t('theme.dark') },
        ]}
      />
    </Group>
  );
}
