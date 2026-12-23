import { PasswordInput } from '@mantine/core'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { STRONG_PASSWORD_LENGTH } from '../book/useBook'

/** A new account's password, typed twice: `value` is null until both are the same. */
export function useNewPassword() {
  const [password, setPassword] = useState('')
  const [again, setAgain] = useState('')
  const clear = () => {
    setPassword('')
    setAgain('')
  }
  return {
    value: password && password === again ? password : null,
    clear,
    password,
    setPassword,
    again,
    setAgain,
  }
}

export function NewPasswordFields({ fields }: { fields: ReturnType<typeof useNewPassword> }) {
  const { t } = useTranslation()
  const { password, again } = fields
  const weak = password.length > 0 && [...password].length < STRONG_PASSWORD_LENGTH
  return (
    <>
      <PasswordInput
        label={t('signIn.newPassword')}
        value={password}
        onChange={(e) => fields.setPassword(e.currentTarget.value)}
        autoComplete="new-password"
        description={weak ? t('book.setup.weak') : undefined}
      />
      <PasswordInput
        label={t('signIn.again')}
        value={again}
        onChange={(e) => fields.setAgain(e.currentTarget.value)}
        autoComplete="new-password"
        error={again.length > 0 && password !== again ? t('book.setup.mismatch') : undefined}
      />
    </>
  )
}
