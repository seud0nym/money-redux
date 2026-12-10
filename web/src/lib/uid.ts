/**
 * A new row uid made in the browser: a UUIDv7 (RFC 9562) as lowercase text, the shape the server makes and
 * every `uid` column accepts. The first 48 bits are the time in Unix epoch milliseconds; the other 74 are
 * random. A new transaction is sent with one, so that sending it again after a lost answer writes nothing
 * new: the server finds the transaction already made with that uid.
 */
export function newUid(): string {
  const bytes = new Uint8Array(16)
  crypto.getRandomValues(bytes)
  let ms = Date.now()
  for (let i = 5; i >= 0; i--) {
    bytes[i] = ms % 256
    ms = Math.floor(ms / 256)
  }
  bytes[6] = 0x70 | (bytes[6] & 0x0f)
  bytes[8] = 0x80 | (bytes[8] & 0x3f)
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}
