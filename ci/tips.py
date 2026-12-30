"""The app's intro tips (app/src/main/java/de/mcdax/wristcards/Tips.kt) for the emulator tests and screenshots.

A fresh install shows a tip on the first deck list, card and answer; a tip covers the screen and its first touch only
closes it. The tests and screens show the app as without tips (every tip seen) unless they are about a tip, so they
install shared_prefs/ui_hints.xml from hints_xml() before starting the app. Builds without the tips ignore the tip
keys in that file, so the same file works for the "before" build of a /screens run.
"""

# Stored keys of the tips (Tip.key in Tips.kt). A new tip in the app needs its key here.
TIPS = ("decks", "swipe", "undo", "back", "menu", "zoom", "buttons", "complication", "labels")


def hints_xml(unseen=(), reveals_seen=False, synced=False, ratings=None):
    """ui_hints.xml with every tip seen except those in `unseen`. reveals_seen: the "Tap to show answer" hint of the
    first cards is over too. synced: a sync has worked (the complication tip waits for one). ratings: cards
    rated so far; by default enough for the question what the buttons should show, if "labels" is unseen."""
    if ratings is None:
        ratings = 10 if "labels" in unseen else 0
    seen = "".join(f"<string>{t}</string>" for t in TIPS if t not in unseen)
    return ("<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>"
            f"<set name=\"tipsSeen\">{seen}</set>"
            + ("<int name=\"revealsSeen\" value=\"99\" />" if reveals_seen else "")
            + ("<boolean name=\"tipsSyncedOnce\" value=\"true\" />" if synced else "")
            + (f"<int name=\"ratingsGiven\" value=\"{ratings}\" />" if ratings else "")
            + "</map>")
