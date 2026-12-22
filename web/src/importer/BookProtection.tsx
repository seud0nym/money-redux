import { Checkbox, Radio, Stack, Text, Title } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import { NewPassword } from '../book/EncryptionSettings'
import { Secret, STRONG_PASSWORD_LENGTH } from '../book/useBook'
import type { Protection } from './useImport'

/** What the user has chosen and typed for the new book's protection. */
export interface ProtectionDraft {
  /** `same` falls back to `other` while the Money file has no password. */
  kind: Protection['kind']
  password: string
  again: string
  confirmedPlain: boolean
}

export const DEFAULT_PROTECTION: ProtectionDraft = {
  kind: 'same',
  password: '',
  again: '',
  confirmedPlain: false,
}

function effectiveKind(draft: ProtectionDraft, moneyPassword: string): Protection['kind'] {
  return draft.kind === 'same' && !moneyPassword ? 'other' : draft.kind
}

/** The protection to send, or null while the choice is not complete. */
export function chosenProtection(draft: ProtectionDraft, moneyPassword: string): Protection | null {
  switch (effectiveKind(draft, moneyPassword)) {
    case 'same':
      return { kind: 'same' }
    case 'other':
      return draft.password && draft.password === draft.again
        ? { kind: 'other', password: new Secret(draft.password) }
        : null
    case 'none':
      return draft.confirmedPlain ? { kind: 'none' } : null
  }
}

/**
 * How the book this import makes is protected (docs/schema-design.md D18.10): with the Money file's
 * own password unless the user chooses another, or none after confirming the risk. For a Money file
 * with no password, a password for the book is asked for, as at setup (D18.9).
 */
export function BookProtection({
  draft,
  onChange,
  moneyPassword,
  disabled,
}: {
  draft: ProtectionDraft
  onChange: (draft: ProtectionDraft) => void
  moneyPassword: string
  disabled: boolean
}) {
  const { t } = useTranslation()
  const kind = effectiveKind(draft, moneyPassword)
  const weak = [...moneyPassword].length < STRONG_PASSWORD_LENGTH
  return (
    <Stack gap="xs" component="section" aria-label={t('import.protection.title')}>
      <Title order={2} size="h4">
        {t('import.protection.title')}
      </Title>
      <Radio.Group
        aria-label={t('import.protection.title')}
        value={kind}
        onChange={(value) =>
          onChange({ ...draft, kind: value as Protection['kind'], confirmedPlain: false })
        }
      >
        <Stack gap="xs">
          {moneyPassword && (
            <Radio value="same" label={t('import.protection.same')} disabled={disabled} />
          )}
          <Radio
            value="other"
            label={t(moneyPassword ? 'import.protection.other' : 'import.protection.choose')}
            disabled={disabled}
          />
          <Radio value="none" label={t('import.protection.none')} disabled={disabled} />
        </Stack>
      </Radio.Group>
      {kind === 'same' && (
        <>
          <Text size="sm">{t('import.protection.sameIntro')}</Text>
          {weak && (
            <Text size="sm" c="dimmed">
              {t('book.setup.weak')}
            </Text>
          )}
        </>
      )}
      {kind === 'other' && (
        <NewPassword
          password={draft.password}
          again={draft.again}
          onPassword={(password) => onChange({ ...draft, password })}
          onAgain={(again) => onChange({ ...draft, again })}
          tried={false}
          labels={{
            password: t('import.protection.password'),
            again: t('import.protection.again'),
          }}
          disabled={disabled}
        />
      )}
      {kind === 'none' ? (
        <>
          <Text size="sm">{t('book.setup.plainRisk')}</Text>
          <Checkbox
            label={t('book.security.removeUnderstood')}
            checked={draft.confirmedPlain}
            onChange={(e) => onChange({ ...draft, confirmedPlain: e.currentTarget.checked })}
            disabled={disabled}
          />
        </>
      ) : (
        <Text size="sm">{t('import.protection.recoveryKey')}</Text>
      )}
    </Stack>
  )
}
