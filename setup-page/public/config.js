// @ts-check
// The only place with relay addresses in this page. A QR code names a relay by its id; an id without an address
// here shows "Reload this page". The Content-Security-Policy in _headers must list the same addresses (tested).

/** @type {Readonly<Record<string, string | null>>} */
export const RELAYS = Object.freeze({
  a: "https://relay01.wristcards.mcdax.de",
  b: "https://relay02.wristcards.mcdax.de",
});
