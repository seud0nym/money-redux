/** Whether `path` is `under` or below it. */
export function isWithin(path: string[], under: string[]): boolean {
  return under.length <= path.length && under.every((name, i) => path[i] === name)
}
