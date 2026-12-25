// The theme's colours in a real browser, which computes them: links and subtle buttons take the
// text's colour, and both it and the grey meet WCAG AA in both themes.
import { ActionIcon, Anchor, Button, MantineProvider, Paper, Text } from '@mantine/core'
import '@mantine/core/styles.css'
import { cleanup, render, screen } from '@testing-library/react'
import { userEvent } from 'vitest/browser'
import { cssVariables, theme } from './theme'

afterEach(cleanup)

const WORDS = {
  text: 'Canary text',
  grey: 'Canary grey',
  link: 'Canary link',
  closed: 'Canary closed',
  icon: 'Canary icon',
  subtle: 'Canary subtle',
  main: 'Canary main',
  red: 'Canary red',
}
const HREF = '#canary'

function show(scheme: 'light' | 'dark') {
  render(
    <MantineProvider theme={theme} cssVariablesResolver={cssVariables} forceColorScheme={scheme}>
      <Paper>
        <Text>{WORDS.text}</Text>
        <Text c="dimmed">{WORDS.grey}</Text>
        <Anchor href={HREF}>{WORDS.link}</Anchor>
        <Anchor href={HREF} c="dimmed">
          {WORDS.closed}
        </Anchor>
        <ActionIcon variant="subtle" aria-label={WORDS.icon} />
        <Button variant="subtle">{WORDS.subtle}</Button>
        <Button>{WORDS.main}</Button>
        <Text c="red">{WORDS.red}</Text>
      </Paper>
    </MantineProvider>,
  )
}

const colour = (name: string) => getComputedStyle(screen.getByText(name)).color
const iconColour = () => getComputedStyle(screen.getByRole('button', { name: 'Canary icon' })).color
const buttonColour = (name: string) => getComputedStyle(screen.getByRole('button', { name })).color

/** The WCAG contrast ratio of two `rgb()` colours. */
function contrast(a: string, b: string) {
  const luminance = (rgb: string) => {
    const [r, g, bl] = rgb
      .match(/\d+/g)!
      .slice(0, 3)
      .map((v) => {
        const c = Number(v) / 255
        return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4
      })
    return 0.2126 * r + 0.7152 * g + 0.0722 * bl
  }
  const [hi, lo] = [luminance(a), luminance(b)].sort((x, y) => y - x)
  return (hi + 0.05) / (lo + 0.05)
}

describe.each(['light', 'dark'] as const)('the %s theme', (scheme) => {
  it('gives links and subtle buttons the colour of text', () => {
    show(scheme)
    const text = colour('Canary text')
    expect(colour('Canary link')).toBe(text)
    expect(iconColour()).toBe(text)
    expect(buttonColour('Canary subtle')).toBe(text)
    expect(buttonColour('Canary main')).not.toBe(text)
  })

  it('has grey text, a closed link included, that meets WCAG AA', () => {
    show(scheme)
    const background = getComputedStyle(document.body).backgroundColor
    const grey = colour('Canary grey')
    expect(colour('Canary closed')).toBe(grey)
    expect(grey).not.toBe(colour('Canary text'))
    expect(contrast(grey, background)).toBeGreaterThanOrEqual(4.5)
    expect(contrast(colour('Canary text'), background)).toBeGreaterThanOrEqual(4.5)
  })

  it('has red text, such as a negative amount, that meets WCAG AA', () => {
    show(scheme)
    const background = getComputedStyle(document.body).backgroundColor
    expect(colour('Canary red')).not.toBe(colour('Canary text'))
    expect(contrast(colour('Canary red'), background)).toBeGreaterThanOrEqual(4.5)
  })

  it('underlines a link on keyboard focus, with an outline', async () => {
    show(scheme)
    const link = screen.getByRole('link', { name: 'Canary link' })
    expect(getComputedStyle(link).textDecorationLine).toBe('none')
    await userEvent.tab()
    expect(document.activeElement).toBe(link)
    expect(getComputedStyle(link).textDecorationLine).toBe('underline')
    expect(getComputedStyle(link).outlineStyle).not.toBe('none')
  })
})
