const MAP: Record<string, string> = {
  a: 'à',
  b: 'ƀ',
  c: 'ç',
  d: 'ð',
  e: 'é',
  f: 'ƒ',
  g: 'ĝ',
  h: 'ĥ',
  i: 'î',
  j: 'ĵ',
  k: 'ķ',
  l: 'ļ',
  m: 'ɱ',
  n: 'ñ',
  o: 'ö',
  p: 'þ',
  q: 'q',
  r: 'ŕ',
  s: 'š',
  t: 'ţ',
  u: 'û',
  v: 'ṽ',
  w: 'ŵ',
  x: 'ẋ',
  y: 'ý',
  z: 'ž',
};

/** Makes a visibly different, longer string; {{placeholders}} are kept as they are. */
export function pseudo(text: string): string {
  const out = text
    .split(/(\{\{[^}]*\}\})/)
    .map((part) =>
      part.startsWith('{{')
        ? part
        : [...part].map((ch) => MAP[ch] ?? MAP[ch.toLowerCase()]?.toUpperCase() ?? ch).join(''),
    )
    .join('');
  return `[!! ${out} ~~~]`;
}

/** Applies pseudo() to every string in a catalogue. */
export function pseudoCatalogue<T>(value: T): T {
  if (typeof value === 'string') return pseudo(value) as T;
  if (value && typeof value === 'object') {
    return Object.fromEntries(Object.entries(value).map(([k, v]) => [k, pseudoCatalogue(v)])) as T;
  }
  return value;
}
