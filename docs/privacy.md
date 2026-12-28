---
title: Wristcards – Privacy policy
---

# Privacy policy

Wristcards for Anki ("the app") is a Wear OS app for studying Anki flashcards on a watch. This policy describes what
happens with your data. Last updated: 28 December 2026.

## Summary

The developer of the app does not collect any of your data and cannot read any of it. The app has no analytics, no
advertising, no crash reporting and no tracking. If you set up the watch from your phone, your sign-in passes through
a service of the developer, encrypted so that only your watch can read it, or stays in your own Wi-Fi if you choose so; see
[Setting up from the phone](#setting-up-from-the-phone).

## What the app stores on your watch

- Your Anki collection (cards, decks, review history), its media files and your settings.
- The address of your Anki server and your user name.
- After you sign in, the sync key that the server returns. It is encrypted with a key from the Android Keystore.
  Your password is never stored.

This data stays on the watch. It is excluded from Android backups. Uninstalling the app deletes it.
From version 1.1.3 on, signing out also deletes your collection, media files, account and sync key.

## What the app sends, and to whom

The app connects to the Anki server that you enter. It sends:

- your user name and password when you sign in,
- your collection, media and reviews when it syncs.

How that server handles your data is up to its operator; see its privacy policy. The app connects to other servers
only while you use "Set up on phone".

## Setting up from the phone

App versions with "Set up on phone" let you type your sign-in on your phone instead of the watch. This is optional;
signing in on the watch works without it.

- **What is sent:** the server address, user name and password that you enter on the setup page. The page encrypts them
  on your phone. The key is only in the QR code that your watch shows, and the page does not send it anywhere. The
  services in between cannot read the message.
- **Who is involved:** the setup page and the service that passes the message on are hosted by
  [Cloudflare](https://www.cloudflare.com/privacypolicy/). If they are not available there, a server of the developer
  can take over; the watch checks which of them answer. If one of them does not answer, the watch may also ask the developer's server and
  [GitHub](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement) for the current
  list of such services; that request contains nothing about you. As with every connection, these servers see the IP
  address of your watch or phone. The developer's server keeps no access log for this.
- **On the same Wi-Fi:** below the code you can choose this way instead. Then your watch itself serves the setup page and
  takes the message, and what you enter goes to none of the services above. (Setting up always starts with the way over the internet, so
  the watch has contacted them by then, but not with anything about you.) The message is encrypted just the same. The page however
  comes to your phone over a connection that is not encrypted: whoever controls the Wi-Fi could replace it and read what
  you enter. So use this way only on a Wi-Fi you trust.
- **How long:** only the watch that showed the code can fetch the message. The service deletes it from its active storage
  when the watch has confirmed that it arrived or cancels the setup, and otherwise when the code expires, after at most
  ten minutes.
- **What may remain:** over the internet, Cloudflare may keep backups for up to 30 days, and operational logs, which can include IP
  addresses, under its own policy. Such a backup can contain the encrypted message, but not its key.
- **On your phone:** the setup page stores nothing and uses no cookies. Your browser may offer to save the password;
  that is up to you.
- **On your watch:** the same as after signing in on the watch, see above.

## Google Play

If you install the app from Google Play, Google processes data for the download and updates under its own
[privacy policy](https://policies.google.com/privacy). The developer only receives the anonymous, aggregated
statistics that Google Play provides to every developer.

## Children

The app is not directed at children and does not knowingly collect any data from anyone.

## Changes

Changes to this policy are published on this page and in the app's
[source repository](https://github.com/mcdax/wristcards).

## Contact

[mcdax@smoluk.com](mailto:mcdax@smoluk.com)
