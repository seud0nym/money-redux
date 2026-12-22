import '@testing-library/jest-dom/vitest'

// Mantine reads these browser APIs, which jsdom lacks, or answers for a window 1024 wide, where the
// header's menu is folded away: no query matches, so tests start in a wide window.
window.matchMedia = ((query: string) => ({
  matches: false,
  media: query,
  onchange: null,
  addListener: () => {},
  removeListener: () => {},
  addEventListener: () => {},
  removeEventListener: () => {},
  dispatchEvent: () => false,
})) as typeof window.matchMedia
window.ResizeObserver ??= class {
  observe() {}
  unobserve() {}
  disconnect() {}
}
// Mantine's dropdowns scroll the active option into view.
Element.prototype.scrollIntoView ??= () => {}
