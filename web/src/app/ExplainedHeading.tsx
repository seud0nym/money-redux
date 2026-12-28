import { Table, Tooltip, UnstyledButton } from '@mantine/core'
import { TOOLTIP_EVENTS } from './iconButton'
import classes from './listTable.module.css'

/** A column heading that says what its figure means, on hover, focus or touch. */
export function ExplainedHeading({ label, hint }: { label: string; hint: string }) {
  return (
    <Table.Th ta="right" className={classes.wide}>
      <Tooltip label={hint} multiline w={260} events={{ ...TOOLTIP_EVENTS, touch: true }}>
        <UnstyledButton fz="inherit" fw="inherit">
          {label}
        </UnstyledButton>
      </Tooltip>
    </Table.Th>
  )
}
