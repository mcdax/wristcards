// Takes the place of public/config.js in the app: "On the same Wi-Fi" the watch serves the page itself and is its
// relay too (app/.../WifiServer.kt), so the address of the one relay is the page's own.
import "./subtle.js";

export const RELAYS = Object.freeze({ w: "" });
