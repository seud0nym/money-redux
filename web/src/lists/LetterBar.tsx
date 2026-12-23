import { Button, Group } from '@mantine/core'
import { useTranslation } from 'react-i18next'
import type { components } from '../api/schema'

type PayeeLetter = components['schemas']['PayeeLetter']

/**
 * A to Z over the payee list, wrapping in a narrow window. `#` holds the names that sort before A.
 * Names that sort after Z (accented letters do) have their own entry after it, only when there are
 * any: they are at the other end of the list from the digits.
 */
export function LetterBar({
  letters,
  selected,
  onSelect,
}: {
  letters: PayeeLetter[]
  selected: string | null
  onSelect: (letter: string) => void
}) {
  const { t } = useTranslation()
  return (
    <Group gap={4} role="group" aria-label={t('lists.payees.letters')}>
      {letters.map(({ letter = '', count }) => {
        if (letter === '~' && !count) return null
        const [text, label] =
          letter === '#'
            ? [t('lists.payees.digitsMark'), t('lists.payees.digits')]
            : letter === '~'
              ? [t('lists.payees.afterZMark'), t('lists.payees.afterZ')]
              : [letter, t('lists.payees.letter', { letter })]
        return (
          <Button
            key={letter}
            size="compact-sm"
            miw={32}
            variant={letter === selected ? 'filled' : 'default'}
            aria-label={label}
            aria-pressed={letter === selected}
            disabled={!count}
            onClick={() => onSelect(letter)}
          >
            {text}
          </Button>
        )
      })}
    </Group>
  )
}
