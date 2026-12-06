import js from '@eslint/js'
import reactHooks from 'eslint-plugin-react-hooks'
import prettier from 'eslint-config-prettier'
import globals from 'globals'
import tseslint from 'typescript-eslint'

const MESSAGE = 'Hard-coded text: use t() with a key from src/i18n/en.json.'
const TEXT_ATTRIBUTES = '/^(aria-label|alt|title|placeholder|label|description)$/'
const STRING = 'Literal[raw=/^[\'"]/]'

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
    // Catches string literals as JSX children or text-attribute values, directly or as a branch of ?: / && / ||
    // (not as arguments of a call such as t('key'), and not numbers).
    files: ['src/**/*.tsx'],
    rules: {
      'no-restricted-syntax': [
        'error',
        ...[
          'JSXText[value=/\\S/]',
          ...[
            'JSXElement > JSXExpressionContainer',
            `JSXAttribute[name.name=${TEXT_ATTRIBUTES}] > JSXExpressionContainer`,
          ].flatMap((container) =>
            [
              container,
              `${container} > ConditionalExpression`,
              `${container} > LogicalExpression`,
            ].map((parent) => `${parent} > :matches(${STRING}, TemplateLiteral)`),
          ),
          `JSXAttribute[name.name=${TEXT_ATTRIBUTES}] > ${STRING}`,
        ].map((selector) => ({ selector, message: MESSAGE })),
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
