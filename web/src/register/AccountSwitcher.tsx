import { Combobox, Text, UnstyledButton, useCombobox } from '@mantine/core'
import { IconChevronDown } from '@tabler/icons-react'
import { useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { useLocation, useNavigate } from 'react-router-dom'
import { accountSections } from '../accounts/accountSections'
import { withoutCountedCash } from '../accounts/accountValue'
import { useAccounts } from '../accounts/useAccounts'
import classes from './AccountSwitcher.module.css'

/** Set on the location a choice navigates to, so that the new page's heading takes the focus. */
const SWITCHED = 'switchedAccount'

/**
 * The account's name in the register's heading: a button that lists the accounts, as the Accounts
 * page groups them, with a search, to open another. Just the name until the accounts are read.
 */
export function AccountSwitcher({ uid, name }: { uid: string; name: string }) {
  const { t } = useTranslation()
  const navigate = useNavigate()
  const { state } = useLocation()
  const { data } = useAccounts()
  const [search, setSearch] = useState('')
  const button = useRef<HTMLButtonElement>(null)
  const combobox = useCombobox({
    onDropdownOpen: () => combobox.focusSearchInput(),
    onDropdownClose: () => {
      combobox.resetSelectedOption()
      setSearch('')
    },
  })

  // The page is new for each account, so the focus would otherwise be left on the body.
  const switched = (state as { [SWITCHED]?: boolean } | null)?.[SWITCHED] === true
  const ready = data !== undefined
  useEffect(() => {
    if (switched && ready) button.current?.focus()
  }, [switched, ready])

  // The highlight would otherwise stay on a place in the list that now holds another account.
  useEffect(() => {
    if (search) combobox.selectFirstOption()
  }, [search, combobox])

  if (!data) return name

  const needle = search.trim().toLocaleLowerCase()
  const listed = withoutCountedCash(data.accounts ?? []).filter(
    (a) => (!a.closed || a.uid === uid) && (a.name ?? '').toLocaleLowerCase().includes(needle),
  )
  const sections = accountSections(data.groups ?? [], listed, t)

  function choose(chosen: string) {
    combobox.closeDropdown()
    if (chosen === uid) button.current?.focus()
    else void navigate(`/accounts/${chosen}`, { state: { [SWITCHED]: true } })
  }

  return (
    <Combobox
      store={combobox}
      onOptionSubmit={choose}
      width={320}
      position="bottom-start"
      classNames={{ dropdown: classes.dropdown }}
    >
      <Combobox.Target targetType="button">
        <UnstyledButton
          ref={button}
          className={classes.name}
          title={t('register.switcher.hint')}
          onClick={() => combobox.toggleDropdown()}
        >
          {name}
          <IconChevronDown size={20} aria-hidden className={classes.icon} />
        </UnstyledButton>
      </Combobox.Target>
      <Combobox.Dropdown>
        <Combobox.Search
          value={search}
          onChange={(e) => setSearch(e.currentTarget.value)}
          aria-label={t('register.switcher.search')}
          placeholder={t('register.switcher.search')}
          onKeyDown={(e) => {
            if (e.key === 'Escape') {
              combobox.closeDropdown()
              button.current?.focus()
            }
          }}
        />
        <Combobox.Options className={classes.options}>
          {sections.map((s) => (
            <Combobox.Group key={s.key} label={s.title}>
              {s.accounts.map((a) => (
                <Combobox.Option key={a.uid} value={a.uid ?? ''} active={a.uid === uid}>
                  {a.name}
                  {a.closed && (
                    <Text span c="dimmed" size="xs" ml="xs">
                      {t('accounts.closedTag')}
                    </Text>
                  )}
                </Combobox.Option>
              ))}
            </Combobox.Group>
          ))}
          {sections.length === 0 && <Combobox.Empty>{t('register.switcher.none')}</Combobox.Empty>}
        </Combobox.Options>
      </Combobox.Dropdown>
    </Combobox>
  )
}
