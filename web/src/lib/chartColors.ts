/**
 * A categorical palette for charts, checked for colour blindness in each theme, in the order to
 * assign it. Neighbours are safe side by side, as in a pie. Where any two may cross, as lines do,
 * only the first three are safe without a second cue.
 */
export const CHART_COLORS = {
  light: ['#257de0', '#f47230', '#00b894', '#f2a600', '#ee7fac', '#008a17'],
  dark: ['#338ced', '#e76624', '#00a888', '#d28e05', '#e24d8b', '#0aac23'],
}
