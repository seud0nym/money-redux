import { createTheme } from '@mantine/core';

// Brand colours: docs/brand/README.md.
export const theme = createTheme({
  primaryColor: 'brand',
  colors: {
    brand: [
      '#fdeceb',
      '#fad6d3',
      '#f5aca6',
      '#f1807a',
      '#ed5b53',
      '#eb4339',
      '#d93a2f',
      '#c03026',
      '#a72820',
      '#8d1d17',
    ],
  },
  primaryShade: { light: 6, dark: 5 },
});
