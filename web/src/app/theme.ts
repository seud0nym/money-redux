import { ActionIcon, Anchor, Button, createTheme, type CSSVariablesResolver } from '@mantine/core'
import classes from './theme.module.css'

// The brand's stamp red (docs/brand/README.md) is the primary colour. It is for main buttons and
// form controls; links and subtle buttons take the text's colour, set here for every page.
export const theme = createTheme({
  primaryColor: 'stamp',
  colors: {
    stamp: [
      '#ffeceb',
      '#fdd8d5',
      '#f7b0ab',
      '#f2867e',
      '#ee625a',
      '#ec4a41',
      '#e2443a',
      '#d93a2f',
      '#c03026',
      '#a8271e',
    ],
  },
  components: {
    Anchor: Anchor.extend({ classNames: { root: classes.anchor } }),
    // A subtle button that asks for no colour of its own takes the text's.
    ActionIcon: ActionIcon.extend({
      vars: (_theme, props) => ({
        root: isPlain(props)
          ? { '--ai-color': TEXT, '--ai-hover': HOVER }
          : ({} as Record<string, string>),
      }),
    }),
    Button: Button.extend({
      vars: (_theme, props) => ({
        root: isPlain(props)
          ? { '--button-color': TEXT, '--button-hover': HOVER }
          : ({} as Record<string, string>),
      }),
    }),
  },
})

const TEXT = 'var(--mantine-color-text)'
const HOVER = 'var(--mantine-color-default-hover)'

function isPlain({ variant, color }: { variant?: string; color?: string }) {
  return variant === 'subtle' && !color
}

/**
 * Links take the text's colour. The grey of secondary text, closed accounts' names included, is
 * darker (light) or lighter (dark) than Mantine's, which is below WCAG AA's 4.5:1 in both themes.
 * So is its light theme's red for text, such as a negative amount.
 */
export const cssVariables: CSSVariablesResolver = () => ({
  variables: {},
  light: {
    '--mantine-color-anchor': TEXT,
    '--mantine-color-dimmed': '#5c636a',
    '--mantine-color-red-text': '#c92a2a',
  },
  dark: {
    '--mantine-color-anchor': TEXT,
    '--mantine-color-dimmed': '#a0a0a0',
    '--mantine-color-red-text': '#ff8787',
  },
})
