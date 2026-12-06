import js from '@eslint/js'
import reactHooks from 'eslint-plugin-react-hooks'
import prettier from 'eslint-config-prettier'
import globals from 'globals'
import tseslint from 'typescript-eslint'

export default tseslint.config(
  { ignores: ['dist', 'node_modules', 'src/api/schema.d.ts'] },
  js.configs.recommended,
  ...tseslint.configs.recommended,
  reactHooks.configs.flat.recommended,
  {
    files: ['src/**/*.{ts,tsx}'],
    languageOptions: { globals: globals.browser },
  },
  {
    // No hard-coded user-facing text: JSX text and text attributes go through react-i18next (CLAUDE.md).
    files: ['src/**/*.tsx'],
    rules: {
      'no-restricted-syntax': [
        'error',
        {
          selector: 'JSXText[value=/\\S/]',
          message: 'Hard-coded text: use t() with a key from src/i18n/en.json.',
        },
        {
          selector: 'JSXElement > JSXExpressionContainer > :matches(Literal, TemplateLiteral)',
          message: 'Hard-coded text: use t() with a key from src/i18n/en.json.',
        },
        {
          selector:
            'JSXAttribute[name.name=/^(aria-label|alt|title|placeholder|label|description)$/] > JSXExpressionContainer > :matches(Literal, TemplateLiteral)',
          message: 'Hard-coded text: use t() with a key from src/i18n/en.json.',
        },
        {
          selector:
            'JSXAttribute[name.name=/^(aria-label|alt|title|placeholder|label|description)$/] > Literal',
          message: 'Hard-coded text: use t() with a key from src/i18n/en.json.',
        },
      ],
    },
  },
  {
    files: ['src/**/*.test.{ts,tsx}', 'src/test/**'],
    languageOptions: { globals: { ...globals.browser, ...globals.vitest } },
    rules: { 'i18next/no-literal-string': 'off' },
  },
  {
    files: ['scripts/**', '*.config.{js,ts,cjs}'],
    languageOptions: { globals: globals.node },
  },
  prettier,
)
