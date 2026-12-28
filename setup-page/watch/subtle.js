// Browsers offer crypto.subtle only to HTTPS pages, and from the watch the page comes over plain HTTP. This adds the
// two calls that protocol.js needs, with AES-GCM of @noble/ciphers. It cannot decrypt.
import { gcm } from "./gcm.js";

/** The raw keys, which nobody gets back from the object that stands for one. */
const keys = new WeakMap();

if (crypto.subtle === undefined) {
  Object.defineProperty(crypto, "subtle", {
    value: Object.freeze({
      async importKey(_format, raw) {
        const key = Object.freeze({});
        // A copy: the caller overwrites its bytes.
        keys.set(key, raw.slice());
        return key;
      },
      async encrypt({ iv, additionalData }, key, data) {
        return gcm(keys.get(key), iv, additionalData).encrypt(data);
      },
    }),
  });
}
