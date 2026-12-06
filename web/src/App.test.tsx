import { render, screen } from '@testing-library/react';
import i18n, { setupI18n } from './i18n';
import { App } from './App';
import { Providers } from './Providers';

beforeAll(async () => {
  await setupI18n('en');
});

test('shows the header logo and the home page from the English catalogue', () => {
  render(
    <Providers>
      <App />
    </Providers>,
  );
  expect(screen.getByRole('img', { name: i18n.t('app.logoAlt') })).toBeInTheDocument();
  expect(screen.getByRole('heading', { name: i18n.t('home.title') })).toBeInTheDocument();
});

test('the pseudo-locale replaces every string', async () => {
  await i18n.changeLanguage('pseudo');
  expect(i18n.t('home.title')).toMatch(/^\[!! .* ~~~\]$/);
  expect(i18n.t('home.server', { status: 'ok', mode: 'standalone' })).toContain('ok');
  await i18n.changeLanguage('en');
});
