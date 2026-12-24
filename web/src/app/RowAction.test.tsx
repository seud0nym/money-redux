import { MantineProvider } from '@mantine/core'
import { IconCheck } from '@tabler/icons-react'
import { act, fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router-dom'
import { vi } from 'vitest'
import { LONG_PRESS_MS, RowAction, TOUCH_TOOLTIP_MS, type RowActionProps } from './RowAction'

const NAME = 'Enter Canary Power'
const TITLE = 'Enter'

type Overrides = Partial<Pick<RowActionProps, 'disabled' | 'reason'>> & { to?: string }

function renderAction({ to, ...props }: Overrides = {}) {
  const onClick = vi.fn()
  const target = to === undefined ? { onClick } : { to }
  render(
    <MantineProvider env="test">
      <MemoryRouter>
        <RowAction icon={IconCheck} label={NAME} title={TITLE} {...target} {...props} />
      </MemoryRouter>
    </MantineProvider>,
  )
  return onClick
}

const button = () => screen.getByRole('button', { name: NAME })

/** A finger held on the button for longer than a long press, then lifted. */
function longPress(element: Element) {
  fireEvent.pointerDown(element, { pointerType: 'touch' })
  act(() => vi.advanceTimersByTime(LONG_PRESS_MS))
  fireEvent.pointerUp(element, { pointerType: 'touch' })
}

describe('RowAction', () => {
  afterEach(() => vi.useRealTimers())

  it('is an icon with the accessible name, and a tooltip on hover', async () => {
    const onClick = renderAction()
    expect(button()).not.toHaveTextContent('Enter')
    expect(button().querySelector('svg')).toHaveAttribute('aria-hidden', 'true')
    await userEvent.hover(button())
    expect(await screen.findByRole('tooltip')).toHaveTextContent('Enter')
    await userEvent.click(button())
    expect(onClick).toHaveBeenCalledTimes(1)
  })

  it('shows its tooltip on keyboard focus', async () => {
    renderAction()
    await userEvent.tab()
    expect(button()).toHaveFocus()
    expect(await screen.findByRole('tooltip')).toHaveTextContent('Enter')
  })

  it('names the action on a long press, without doing it', () => {
    vi.useFakeTimers()
    const onClick = renderAction()
    longPress(button())
    fireEvent.click(button(), { detail: 1 })
    expect(screen.getByRole('tooltip')).toHaveTextContent('Enter')
    expect(onClick).not.toHaveBeenCalled()
    act(() => vi.advanceTimersByTime(TOUCH_TOOLTIP_MS))
    expect(screen.queryByRole('tooltip')).not.toBeInTheDocument()
  })

  it('does the action on a tap, and after a long press that sent no click', () => {
    vi.useFakeTimers()
    const onClick = renderAction()
    longPress(button())
    fireEvent.pointerDown(button(), { pointerType: 'touch' })
    fireEvent.pointerUp(button(), { pointerType: 'touch' })
    fireEvent.click(button(), { detail: 1 })
    expect(onClick).toHaveBeenCalledTimes(1)
  })

  it('keeps the browser menu from a held finger, but not from a later right-click', () => {
    vi.useFakeTimers()
    renderAction({ to: '/accounts/a-1/edit' })
    const link = screen.getByRole('link', { name: NAME })
    fireEvent.pointerDown(link, { pointerType: 'touch' })
    expect(fireEvent.contextMenu(link)).toBe(false)
    fireEvent.pointerUp(link, { pointerType: 'touch' })
    fireEvent.pointerDown(link, { pointerType: 'mouse', button: 2 })
    expect(fireEvent.contextMenu(link)).toBe(true)
  })

  it('stays focusable when unavailable, says why, and does nothing', async () => {
    const onClick = renderAction({ disabled: true, reason: 'No account: a reminder only' })
    expect(button()).toHaveAttribute('aria-disabled', 'true')
    expect(button()).toHaveAccessibleDescription('No account: a reminder only')
    await userEvent.tab()
    expect(button()).toHaveFocus()
    expect(await screen.findByRole('tooltip')).toHaveTextContent('No account: a reminder only')
    await userEvent.click(button())
    expect(onClick).not.toHaveBeenCalled()
  })

  it('is a link when given an address, and does not follow it on a long press', () => {
    vi.useFakeTimers()
    renderAction({ to: '/accounts/a-1/edit' })
    const link = screen.getByRole('link', { name: NAME })
    expect(link).toHaveAttribute('href', '/accounts/a-1/edit')
    longPress(link)
    // False: the click's default, which follows the link, was prevented.
    expect(fireEvent.click(link, { detail: 1 })).toBe(false)
  })
})
