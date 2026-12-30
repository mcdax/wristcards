#!/usr/bin/env python3
"""End-to-end flow test: sync with a real Anki sync server, card rendering, rating, undo and a sync conflict,
the password field of the sign-in form, a failed sign-in, "Set up on phone" and the display orientation.

Usage: flow_test.py <adb serial> <server endpoint> <user:password> <demo collection.anki2> [<setup relay>]
Needs the anki Python package (server-side checks act as a second Anki client) and a running sync server
(`python -m anki.syncserver`) that the debug build reaches with its built-in account (local.properties).
The app's own collection is read by pulling it from the device and querying it with sqlite3.
The setup relay is a local one (`wrangler dev` in relay/, e.g. http://127.0.0.1:8787); without it the steps of "Set up
on phone" fail. They also need Node (ci/setup_send.mjs plays the phone) and the Python packages zxing-cpp and Pillow.
FLOW_PART=sync or FLOW_PART=ui runs only that part of the steps (two CI jobs, see tests.yml), after the first ones, which
both need; without it all of them. So no step may rely on what a step of the other part leaves behind.
Checks use the UI tree (uiautomator dump), never screenshots: shown texts and image descriptions. The one exception is
the QR code of "Set up on phone", which is scanned from a screenshot.
"""
import http.server
import io
import json
import os
import re
import secrets
import shutil
import socket
import sqlite3
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

import zxingcpp
from anki.collection import Collection
from anki.sync_pb2 import SyncCollectionResponse
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from tips import TIPS, hints_xml  # noqa: E402
import sync_redirect  # noqa: E402

SERIAL, ENDPOINT, CREDENTIALS, DEMO = sys.argv[1:5]
RELAY = sys.argv[5].rstrip("/") if len(sys.argv) > 5 else ""
# The built-in setup page: the debug build keeps it when only the relays are replaced.
PAGE = "https://setup.wristcards.mcdax.de"
USER, PASSWORD = CREDENTIALS.split(":", 1)
PKG = "de.mcdax.wristcards"
TMP = tempfile.mkdtemp(prefix="flow-")
# Real answers only; the demo collection also has manual rescheduling entries (type 4).
REVIEWS = "type between 0 and 3"
# Display of every emulator in the workflow (wearos_large_round), as in the taps below.
SIZE = 454
passed, failed, skipped = 0, 0, 0
PARTS = ("sync", "ui")
PART = os.environ.get("FLOW_PART")
if PART and PART not in PARTS:
    sys.exit(f"Unknown FLOW_PART {PART!r}; known: {PARTS}")
part = None  # the part the next steps belong to; None: they run in both


class Failure(Exception):
    pass


class Skip(Exception):
    """The step cannot run on this device at all; the message says why."""


def adb(*args, timeout=60, binary=False, input_text=None):
    r = subprocess.run(["adb", "-s", SERIAL, *args], capture_output=True, text=not binary, timeout=timeout,
                       **({"input": input_text} if input_text is not None else {"stdin": subprocess.DEVNULL}))
    if r.returncode != 0:
        raise Failure(f"adb {' '.join(args)!r} failed: {r.stderr!r}")
    return r.stdout


def sh(cmd, timeout=60):
    return adb("shell", cmd, timeout=timeout)


def ui_tree():
    sh("uiautomator dump /sdcard/flow.xml >/dev/null")
    return ET.fromstring(sh("cat /sdcard/flow.xml"))


def nodes(tree):
    """A UI tree's nodes as (text, content description, center)."""
    found = []
    for n in tree.iter("node"):
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds", "[0,0][0,0]")))
        found.append((n.get("text", ""), n.get("content-desc", ""), ((x1 + x2) // 2, (y1 + y2) // 2)))
    return found


def ui():
    """Visible nodes as (text, content description, center)."""
    return nodes(ui_tree())


def wait_for(pattern, timeout=30, desc=False):
    """First node whose text (or content description) matches; fails with the visible texts otherwise."""
    end = time.time() + timeout
    seen = []
    while time.time() < end:
        seen = ui()
        for node in seen:
            if re.search(pattern, node[1] if desc else node[0]):
                return node
        time.sleep(1)
    raise Failure(f"{pattern!r} not shown; visible: {[n[0] or n[1] for n in seen if n[0] or n[1]]}")


def tap(node):
    sh(f"input tap {node[2][0]} {node[2][1]}")


def finger_tap(node):
    """A tap as a finger does it: it moves by a few pixels before it lifts. `input tap` never moves."""
    x, y = node[2]
    sh(f"input swipe {x} {y} {x + 3} {y + 2} 120")


def scroll_to(pattern, desc=False, tree=False, band=(0.2, 0.8), middle=0.5):
    """Like wait_for, but scrolls the list until the node lies well inside the display, where a tap hits it
    (a row at the edge of the round display is shrunk and partly outside). With tree also returns the UI tree
    the node was found in. The swipes are centred at middle: a page with a fixed button at the bottom needs them higher,
    a swipe that starts on the button scrolls nothing."""
    low, high = SIZE * band[0], SIZE * band[1]
    half = min(0.22, (band[1] - band[0]) * 0.4)
    seen = []
    for _ in range(25):
        root = ui_tree()
        seen = nodes(root)
        hits = [n for n in seen if re.search(pattern, n[1] if desc else n[0])]
        for node in hits:
            if low <= node[2][1] <= high:
                return (node, root) if tree else node
        # Slow and shorter than the accepted band is high: no swipe carries the node past it.
        up = f"input swipe {SIZE // 2} {int(SIZE * (middle + half))} {SIZE // 2} {int(SIZE * (middle - half))} 1000"
        down = f"input swipe {SIZE // 2} {int(SIZE * (middle - half))} {SIZE // 2} {int(SIZE * (middle + half))} 1000"
        sh(down if hits and hits[0][2][1] < low else up)
        time.sleep(0.5)
    raise Failure(f"{pattern!r} not found by scrolling; visible: {[n[0] or n[1] for n in seen if n[0] or n[1]]}")


def start(deck=None):
    sh(f"am force-stop {PKG}")
    sh(f"am start -W -n {PKG}/.MainActivity" + (f" --es deck '{deck}'" if deck else "") + " >/dev/null")


def device_revlog():
    """(count, last ease) of the review log in the app's collection; the app is stopped first."""
    return read_revlog(device_db())


def read_revlog(db):
    count, ease = db.execute(f"select count(*), (select ease from revlog where {REVIEWS} order by id desc limit 1)"
                             f" from revlog where {REVIEWS}").fetchone()
    db.close()
    return count, ease


def expect_reviews(want, what, ease=None):
    """Fails unless the review log has exactly `want` entries (and `ease` as the last one's). The app saves a moment
    after the tap, and stopping it too early would lose the review: so it runs on until the entry is there, and for a
    moment longer, in which nothing may follow. What counts is the log of the stopped app after that."""
    end = time.time() + 10
    while time.time() < end:
        try:
            if read_revlog(pull_collection("running.anki2"))[0] == want:
                break
        except sqlite3.Error:
            pass  # copied while the app was writing
        time.sleep(0.5)
    time.sleep(2)
    count, last = device_revlog()
    if count != want or ease not in (None, last):
        raise Failure(f"{what}: the review log has {count} entries (last ease {last});"
                      f" want {want}" + (f" with ease {ease} last" if ease else ""))


def device_db():
    """The app's collection, pulled from the device; the app is stopped first."""
    sh(f"am force-stop {PKG}")
    return pull_collection("device.anki2")


def pull_collection(name):
    local = os.path.join(TMP, name)
    for suffix in ("", "-wal"):
        path = local + suffix
        if os.path.exists(path):
            os.remove(path)
        try:
            data = adb("exec-out", "run-as", PKG, "cat", f"files/collection.anki2{suffix}", binary=True)
        except Failure:
            continue
        if data:
            open(path, "wb").write(data)
    return sqlite3.connect(local)


def server_client():
    """Fresh second client with the server's collection (full download)."""
    path = os.path.join(TMP, f"client-{time.time_ns()}.anki2")
    col = Collection(path)
    auth = col.sync_login(username=USER, password=PASSWORD, endpoint=ENDPOINT)
    r = col.sync_collection(auth, sync_media=False)
    if r.required != SyncCollectionResponse.NO_CHANGES:
        col.close_for_full_sync()
        col.full_upload_or_download(auth=auth, server_usn=r.server_media_usn, upload=False)
        col.reopen(after_full_sync=True)
    return col, auth


def server_revlog_count():
    col, _ = server_client()
    count = col.db.scalar(f"select count() from revlog where {REVIEWS}")
    col.close()
    return count


def step(name, fn):
    global passed, failed, skipped
    if PART and part and part != PART:
        return
    t = time.time()
    try:
        fn()
        print(f"OK   {name} ({time.time() - t:.0f}s)", flush=True)
        passed += 1
    except Skip as e:
        print(f"SKIP {name} ({e})", flush=True)
        skipped += 1
    except Exception as e:  # noqa: BLE001 - every failure is reported and the next step still runs
        print(f"FAIL {name}: {e}", flush=True)
        failed += 1
        try:  # screenshot of the failing state for the artifact, for humans only
            open(f"flow-fail-{passed + failed + skipped}.png", "wb").write(adb("exec-out", "screencap", "-p", binary=True))
        except Exception:  # noqa: BLE001
            pass


def upload_demo():
    path = os.path.join(TMP, "upload.anki2")
    shutil.copy(DEMO, path)
    shutil.copytree(DEMO.replace(".anki2", ".media"), path.replace(".anki2", ".media"), dirs_exist_ok=True)
    col = Collection(path)
    auth = col.sync_login(username=USER, password=PASSWORD, endpoint=ENDPOINT)
    r = col.sync_collection(auth, sync_media=False)
    col.close_for_full_sync()
    col.full_upload_or_download(auth=auth, server_usn=r.server_media_usn, upload=True)
    col.reopen(after_full_sync=True)
    col.sync_media(auth)
    while col.media_sync_status().active:
        time.sleep(0.5)
    col.close()


def first_sync():
    sh(f"pm clear {PKG} >/dev/null")
    # Per-app languages exist from Android 13 on; older emulator images run in English anyway.
    if SDK >= 33:
        sh(f"cmd locale set-app-locales {PKG} --locales en-US")
    # Some emulator images have no Wi-Fi network, only a cellular-like one; the app syncs there only if allowed.
    # The rating toast stays 30 s, so a test sees it go away only for the reason it checks.
    adb("shell", "cat > /data/local/tmp/flow-settings.xml; chmod 644 /data/local/tmp/flow-settings.xml",
        input_text="<?xml version='1.0' encoding='utf-8' standalone='yes' ?>"
                   "<map><boolean name=\"cellularSync\" value=\"true\" />"
                   "<int name=\"ratedNoteSeconds\" value=\"30\" /></map>")
    sh(f"run-as {PKG} sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/flow-settings.xml shared_prefs/settings.xml'")
    # The steps are about other things than the intro tips; the tip steps below show them on purpose.
    set_tips()
    start()
    wait_for(r"Geography", timeout=120)
    wait_for(r"Synced", timeout=60)


def set_tips(unseen=(), synced=False, ratings=None):
    """The app's UI hints with every intro tip seen except `unseen` (ci/tips.py); None: none seen, as after installing.
    synced: a sync has worked, which the tip about the watch face waits for. ratings: as in hints_xml.
    The "Tap to show answer" counter starts at 0 either way. The app is stopped first, it would write its own back."""
    sh(f"am force-stop {PKG}")
    if unseen is None:
        sh(f"run-as {PKG} rm -f shared_prefs/ui_hints.xml")
        return
    adb("shell", "cat > /data/local/tmp/flow-hints.xml; chmod 644 /data/local/tmp/flow-hints.xml", input_text=hints_xml(unseen, synced=synced, ratings=ratings))
    sh(f"run-as {PKG} sh -c 'mkdir -p shared_prefs && cp /data/local/tmp/flow-hints.xml shared_prefs/ui_hints.xml'")


def native_title_bar_hidden():
    wait_for(r"Geography")
    title_bar_ids = ("android:id/action_bar", "android:id/action_bar_container", "android:id/action_bar_title")
    for node in ui_tree().iter("node"):
        if node.get("package") != PKG:
            continue
        view_id = node.get("resource-id")
        if view_id in title_bar_ids or (view_id == "android:id/title" and node.get("text") == "Wristcards"):
            raise Failure("Android's native title bar is visible above the deck list")


def system_bars():
    """Frames (left, top, right, bottom) of the visible status and navigation bars; Wear OS has none."""
    frames = set()
    # Android 14 and later name the types statusBars and navigationBars, earlier versions ITYPE_...
    pattern = (r"InsetsSource [^\n]*type=(?:statusBars|navigationBars|ITYPE_STATUS_BAR|ITYPE_NAVIGATION_BAR)"
               r" frame=\[(\d+),(\d+)\]\[(\d+),(\d+)\] visible=true")
    for match in re.finditer(pattern, sh("dumpsys window displays")):
        left, top, right, bottom = map(int, match.groups())
        if right > left and bottom > top:
            frames.add((left, top, right, bottom))
    return frames


def clear_of_system_bars():
    # From Android 15 an app is laid out behind the status and navigation bar. Wear OS has no such bars, so this
    # step cannot fail there; on an Android watch without Wear OS they covered the sync line and the rating buttons.
    bars = system_bars()

    def check(where):
        for node in ui_tree().iter("node"):
            if node.get("package") != PKG or not node.get("text"):
                continue
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds", "[0,0][0,0]")))
            for left, top, right, bottom in bars:
                if x1 < right and left < x2 and y1 < bottom and top < y2:
                    raise Failure(f"{node.get('text')!r} {where} at {node.get('bounds')} is under the system bar"
                                  f" at [{left},{top}][{right},{bottom}]")

    start("Biology")
    wait_for(r"\[(\.\.\.|…)\]")
    sh("input tap 227 180")
    wait_for(r"Good")
    check("on the answer side")
    start()
    wait_for(r"Geography")
    check("in the deck list")


def cloze():
    start("Biology")
    wait_for(r"\[(\.\.\.|…)\]")
    sh("input tap 227 180")
    wait_for(r"mitochondria|photosynthesis|guanine|four")


def lists():
    start("Physics")
    text = wait_for(r"inertia")[0]
    # Inline "A · B · C" lists become bullet paragraphs (the UI tree drops paragraph breaks, so check the items).
    if not all(f"• {item}" in text for item in ("inertia", "acceleration", "action and reaction")) or "·" in text:
        raise Failure(f"list not turned into bullets: {text!r}")


def image():
    start("Flags")
    wait_for(r"^Image$", timeout=60, desc=True)


def sync_outcome(timeout=90):
    """Waits until the deck list's sync has finished; True if it succeeded."""
    return wait_for(r"^✓ Synced|^⚠ Sync failed", timeout=timeout)[0].startswith("✓")


def rate_and_sync():
    start("Spanish")
    wait_for(r".")
    sh("input tap 227 180")
    tap(wait_for(r"^Good"))
    time.sleep(1.5)
    sh("input keyevent BACK")  # back to the deck list syncs
    wait_for(r"Geography")
    # Let the app's sync finish before this test reads the server: both at once is refused by the server
    # ("Only one copy of Anki can sync"). If it still clashed with an earlier client, sync once more.
    if not sync_outcome():
        start("Spanish")
        wait_for(r".")
        sh("input keyevent BACK")
        wait_for(r"Geography")
        if not sync_outcome():
            raise Failure(f"sync failed twice; visible: {[n[0] for n in ui() if n[0]]}")
    # Wait for the sync to reach the server before stopping the app (slow emulators take a while).
    end = time.time() + 90
    while (server := server_revlog_count()) != 1:
        if time.time() > end:
            raise Failure(f"server review log has {server} entries, want 1")
        time.sleep(3)
    count, ease = device_revlog()
    if (count, ease) != (1, 3):
        raise Failure(f"device review log {count} entries, last ease {ease}; want 1 entry with ease 3 (Good)")


def undo():
    start("Spanish")
    wait_for(r".")
    sh("input tap 227 180")
    tap(wait_for(r"^Good"))
    tap(wait_for(r"^Undo$", timeout=5, desc=True))
    expect_reviews(1, "after undo")


def toast_ends_on_next_answer():
    start("Spanish")
    wait_for(r".")
    sh("input tap 227 180")
    tap(wait_for(r"^Good"))
    wait_for(r"^Undo$", timeout=5, desc=True)
    sh("input tap 227 180")  # show the next card's answer
    wait_for(r"^Again")  # rating buttons, not the toast ("Good")
    end = time.time() + 5
    while any(n[1] == "Undo" for n in ui()):
        if time.time() > end:
            raise Failure("the undo toast of the previous card is still shown with the next answer")
        time.sleep(1)


def rate_last_card():
    """Shows and grades the only card of the Flags deck, so the deck is finished afterwards."""
    start("Flags")
    wait_for(r"Which country")
    sh("input tap 227 180")
    # Easy: a new card graded Good stays in learning and comes right back, so the deck would not be finished.
    tap(wait_for(r"^Easy"))
    return wait_for(r"^Back to decks$", timeout=10)


def done_back_reachable():
    # The rating toast used to cover the button of the finished deck; the tap then hit the toast.
    tap(rate_last_card())
    wait_for(r"Geography", timeout=10)


def done_undo():
    rate_last_card()
    tap(wait_for(r"^Undo$", timeout=5, desc=True))
    # The card comes back with its answer and the rating buttons, as after any undo.
    wait_for(r"^Japan$", timeout=10)
    wait_for(r"^Again")


def done_undo_suspend():
    # Suspending the last card finishes the deck as grading it does. Undo is in view there and puts the card back.
    start("Flags")
    wait_for(r"Which country")
    long_press()
    tap(wait_for(r"^Suspend$", timeout=5))
    wait_for(r"Well done", timeout=10)
    wait_for(r"^Suspended$", timeout=5)
    tap(wait_for(r"^Undo$", timeout=5, desc=True))
    # The card was on its question, so that is the side it comes back on.
    wait_for(r"Which country", timeout=10)
    absent(r"^Again", seconds=1)


def conflict():
    # Local change that is not synced yet: rate, then stop the app before it leaves the deck.
    start("Spanish")
    wait_for(r".")
    sh("input tap 227 180")
    tap(wait_for(r"^Good"))
    time.sleep(1.5)
    sh(f"am force-stop {PKG}")
    # Meanwhile another client changes the schema on the server: now only a full sync is possible.
    col, auth = server_client()
    col.set_schema_modified()
    r = col.sync_collection(auth, sync_media=False)
    col.close_for_full_sync()
    col.full_upload_or_download(auth=auth, server_usn=r.server_media_usn, upload=True)
    col.reopen(after_full_sync=True)
    col.close()
    start()
    wait_for(r"Which version wins", timeout=90)
    tap(wait_for(r"^Use server version$"))
    wait_for(r"Synced", timeout=90)
    count, _ = device_revlog()
    if count != 1:
        raise Failure(f"after using the server version the device has {count} reviews, want the server's 1")


def work_jobs():
    """(namespace, id) of the jobs WorkManager has planned for the app, and the job scheduler's lines about the app.
    From Android 14 on WorkManager puts its jobs in a namespace: "JOB androidx.work.systemjobscheduler:u0a93/1: ...",
    before "JOB #u0a93/1: ..."."""
    out = sh("dumpsys jobscheduler")
    jobs = sorted(set(re.findall(r"JOB (?:(\S+?):)?[^\s/]+/(\d+):[^\n]*" + re.escape(PKG) + r"/androidx\.work\.", out)))
    return jobs, [line.strip() for line in out.splitlines() if PKG in line][:12]


def background_sync():
    # The app only goes to the background: a force stop would drop its planned work until the next start.
    start()
    wait_for(r"Geography")
    sync_outcome()
    sh("input keyevent HOME")
    time.sleep(2)
    jobs, lines = work_jobs()
    # The periodic sync and the run after the day rollover.
    if len(jobs) < 2:
        raise Failure(f"want 2 planned background jobs, found {jobs}; job scheduler lines: {lines}")
    # Meanwhile another client adds a card on the server.
    col, auth = server_client()
    note = col.new_note(col.models.by_name("Basic") or col.models.by_name("Einfach"))
    note.fields[0], note.fields[1] = "Added elsewhere", "arrives in the background"
    col.add_note(note, col.decks.id("Languages::Spanish"))
    col.sync_collection(auth, sync_media=False)
    col.close()
    # Run the planned jobs now instead of waiting hours (-f ignores the network and battery constraints).
    sh("logcat -c")
    for namespace, job in jobs:
        sh("cmd jobscheduler run -f" + (f" -n {namespace}" if namespace else "") + f" {PKG} {job}")
    end = time.time() + 120
    while "background sync: Ok" not in (log := sh("logcat -d -s Wristcards:I")):
        if time.time() > end:
            raise Failure(f"no successful background sync; log: {log[-1500:]!r}")
        time.sleep(3)
    db = device_db()
    found = db.execute("select count() from notes where flds like 'Added elsewhere%'").fetchone()[0]
    db.close()
    if found != 1:
        raise Failure(f"the card added on the server is {found} times in the app's collection, want 1")


def open_settings(page):
    """From a fresh start to a settings page (its row on the settings overview)."""
    start()
    wait_for(r"Geography")
    tap(scroll_to(r"Settings$"))
    wait_for(r"^Cards$")
    tap(scroll_to(page))


def keyboard_shown():
    """Whether an on-screen keyboard is up; on a watch it covers the app.
    Android 14 and later name the type ime, earlier versions ITYPE_IME (as for the system bars above)."""
    return re.search(r"InsetsSource [^\n]*type=(?:ime|ITYPE_IME)[^\n]* visible=true", sh("dumpsys window displays")) is not None


class EvdevTap:
    """Taps via the emulator's multi-touch device, as a real finger does (TOOL_TYPE_FINGER).
    Android 11's `input tap` leaves toolType as TOOL_TYPE_UNKNOWN, for which Compose skips its 48 dp minimum touch
    target expansion; Android 12+ `cmd input` sets TOOL_TYPE_FINGER."""

    EV_SYN, EV_KEY, EV_ABS = 0, 1, 3
    BTN_TOUCH = 0x14A
    SLOT, X, Y, TRACKING_ID, PRESSURE = 0x2F, 0x35, 0x36, 0x39, 0x3A

    def __init__(self):
        devices = sh("getevent -pl").split("add device ")[1:]
        touch = []
        for d in devices:
            ranges = {n: (int(lo), int(hi)) for n, lo, hi in
                      re.findall(r"(ABS_MT_\w+)\s*: value -?\d+, min (-?\d+), max (-?\d+)", d)}
            if "ABS_MT_POSITION_X" in ranges:
                name = re.search(r'name:\s*"([^"]*)"', d).group(1)
                touch.append((name, re.match(r"\d+: (\S+)", d).group(1), ranges))
        if not touch:
            raise Failure("no multi-touch device found")
        touch.sort(key=lambda t: (int(re.search(r"(\d+)$", t[0]).group(1)) if re.search(r"\d+$", t[0]) else 0, t[1]))
        _, self.device, self.ranges = touch[0]
        self.event = "<qqHHi" if "64" in sh("getprop ro.product.cpu.abi") else "<llHHi"
        self.size = tuple(map(int, re.search(r"(\d+)x(\d+)", sh("wm size").splitlines()[-1]).groups()))
        self.tracking = 200
        if sh(f"test -w {self.device} && echo writable || true").strip() != "writable":
            adb("root", timeout=30)
            time.sleep(3)
            adb("wait-for-device", timeout=60)
            sh(f"test -w {self.device}")

    def ev(self, typ, code, value):
        return struct.pack(self.event, 0, 0, typ, code, value)

    def raw(self, axis, value, limit):
        lo, hi = self.ranges[axis]
        return lo + round(value * (hi - lo + 1) / limit)

    def tap(self, x, y):
        self.tracking += 1
        pressure = self.ev(self.EV_ABS, self.PRESSURE, self.ranges["ABS_MT_PRESSURE"][1] // 2) \
            if "ABS_MT_PRESSURE" in self.ranges else b""
        down = (self.ev(self.EV_ABS, self.SLOT, 0) + self.ev(self.EV_ABS, self.TRACKING_ID, self.tracking) +
                self.ev(self.EV_ABS, self.X, self.raw("ABS_MT_POSITION_X", x, self.size[0])) +
                self.ev(self.EV_ABS, self.Y, self.raw("ABS_MT_POSITION_Y", y, self.size[1])) +
                pressure + self.ev(self.EV_KEY, self.BTN_TOUCH, 1) + self.ev(self.EV_SYN, 0, 0))
        up = self.ev(self.EV_ABS, self.TRACKING_ID, -1) + self.ev(self.EV_KEY, self.BTN_TOUCH, 0) + self.ev(self.EV_SYN, 0, 0)
        for name, data in (("down", down), ("up", up)):
            local = os.path.join(TMP, f"tap-{name}")
            open(local, "wb").write(data)
            adb("push", local, f"/data/local/tmp/flow-tap-{name}")
        sh(f"cat /data/local/tmp/flow-tap-down > {self.device}; sleep 0.05; cat /data/local/tmp/flow-tap-up > {self.device}")


def password_field():
    """The sign-in form's password field as (text, x, y1, y2) and its eye button as (label, x, y1, y2),
    scrolled near the middle; [y1, y2] are Compose's 48 dp touch bounds (scaled by edgeFit near the round edge)."""
    eye, tree = scroll_to(r"^(Show|Hide) password$", desc=True, tree=True, band=(0.32, 0.68))
    ey1, ey2 = None, None
    for node in tree.iter("node"):
        if node.get("content-desc") == eye[1]:
            _, ey1, _, ey2 = map(int, re.findall(r"\d+", node.get("bounds", "[0,0][0,0]")))
            break
    for node in tree.iter("node"):
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds", "[0,0][0,0]")))
        # The field in the eye's row; server and user name are fields too.
        if node.get("class") == "android.widget.EditText" and y1 <= eye[2][1] <= y2:
            return (node.get("text", ""), (x1 + x2) // 2, y1, y2), (eye[1], eye[2][0], ey1, ey2)
    raise Failure(f"no input field next to the eye button at {eye[2]}")


def password_eye():
    # Entering a password blind on a watch keyboard hardly works: the eye shows it, a second tap hides it again.
    # Checked by the field's text in the UI tree: dots or the password. (Its password attribute says nothing
    # here: on the emulators it stays true while the text is shown.)
    # The visible pill is ~37-40 dp high (~66-73 px), while Compose's 48 dp touch bounds [y1, y2] extend ~7-11 px
    # further up and down: tapping 4 px inside y1/y2 hits outside the visible pill and inside the 48 dp target.
    secret = "wrist42cards"
    masked = "•" * len(secret)
    evdev = EvdevTap() if SDK < 31 else None

    def finger_tap(x, y):
        if evdev:
            evdev.tap(x, y)
        else:
            sh(f"input tap {x} {y}")

    def expect(what, text, eye_label):
        end = time.time() + 15
        while True:
            field, eye = password_field()
            if (field[0], eye[0]) == (text, eye_label):
                for kind, (_, _, y1, y2) in (("field", field), ("eye button", eye)):
                    if y2 - y1 < 80:
                        raise Failure(f"{what}: {kind} touch height is {y2 - y1} px, want 48 dp (>= 80 px)")
                return field, eye
            if time.time() > end:
                raise Failure(f"{what}: the field shows {field[0]!r} and the button says {eye[0]!r};"
                              f" want {text!r} and {eye_label!r}")
            time.sleep(1)

    open_settings(r"^Sync")
    tap(scroll_to(r"^Server & account$"))
    field, _ = expect("empty form", "", "Show password")
    finger_tap(field[1], field[3] - 4)
    # The tap brings up the on-screen keyboard. It is closed before typing: `input text` types like a hardware
    # keyboard, and the Wear OS 7 keyboard keeps such keys in its own preview and drops them when it closes. With
    # the keyboard closed the keys go to the field, which keeps the focus.
    close_keyboard(appear=15)
    sh(f"input text {secret}")
    _, eye = expect("after typing", masked, "Show password")
    finger_tap(eye[1], eye[2] + 4)
    _, eye = expect("after a tap above the visible pill on the eye", secret, "Hide password")
    finger_tap(eye[1], eye[3] - 4)
    expect("after a second tap below the visible pill on the eye", masked, "Show password")


def close_keyboard(appear=4):
    """Closes the on-screen keyboard if a tap brought it up, waiting up to `appear` seconds for it to come up;
    the focused field keeps the focus (see password_eye). Some images bring up none: then it only waits.
    On slow emulators the first back key does not always close it, so it is sent again if the keyboard stays."""
    end = time.time() + appear
    while not (shown := keyboard_shown()) and time.time() < end:
        time.sleep(0.5)
    if not shown:
        return
    for sent in range(3):
        if sent:
            print(f"     the keyboard stayed after back key {sent}, sending another")
        sh("input keyevent BACK")
        end = time.time() + 8
        while keyboard_shown():
            if time.time() > end:
                break
            time.sleep(0.5)
        else:
            # It counts as hidden from the back key on, but its window stays for a moment and still takes keys:
            # KEYCODE_MOVE_END got lost there, and what was behind the cursor stayed in the field.
            end = time.time() + 5
            while not re.search(r"mImeWindowVis=0\b", sh("dumpsys input_method")) and time.time() < end:
                time.sleep(0.2)
            return
    raise Failure("the on-screen keyboard is still shown after three back keys")


def form_field(label):
    """The sign-in form's input field under the label, scrolled near the middle, as (text, center)."""
    lab, tree = scroll_to(rf"^{re.escape(label)}$", tree=True, band=(0.25, 0.6))
    best = None
    for node in tree.iter("node"):
        if node.get("class") != "android.widget.EditText":
            continue
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds", "[0,0][0,0]")))
        if y1 >= lab[2][1] and (best is None or y1 < best[2]):
            best = (node.get("text", ""), ((x1 + x2) // 2, (y1 + y2) // 2), y1)
    if best is None:
        raise Failure(f"no input field under {label!r}")
    return best[0], best[1]


def type_into(label, text, masked=False):
    """Replaces the content of the field under the label (only letters, digits and :/.@ in text).
    A keyboard that comes up after close_keyboard stopped waiting can swallow keys (see password_eye): so the text is
    typed only into a field that is seen empty, and if it does not arrive, all of it is done again, up to three times."""
    want = "\u2022" * len(text) if masked else text
    shown = None
    for _ in range(3):
        close_keyboard(appear=0)
        _, center = form_field(label)
        sh(f"input tap {center[0]} {center[1]}")
        close_keyboard()
        for _ in range(3):
            sh("input keyevent KEYCODE_MOVE_END")
            sh("input keyevent " + " ".join(["KEYCODE_DEL"] * 80))
            close_keyboard(appear=0)
            if not (shown := form_field(label)[0]):
                break
        else:
            continue
        if text:
            sh(f"input text '{text}'")
        end = time.time() + 8
        while True:
            close_keyboard(appear=0)
            if (shown := form_field(label)[0]) == want:
                return
            if time.time() > end:
                break
            time.sleep(1)
    raise Failure(f"the field {label!r} shows {shown!r}, want {want!r}")


def app_prefs(name="*"):
    return adb("exec-out", f"run-as {PKG} sh -c 'cat shared_prefs/{name}.xml 2>/dev/null; true'")


def app_log():
    """Logcat of the app's own process only. Other processes may log what the test types: adbd on Android 17
    logs every `input text` command it runs."""
    pids = sh(f"pidof {PKG}").split()
    if len(pids) != 1:
        raise Failure(f"want one process of the app, pidof says {pids!r}")
    return sh(f"logcat -d --pid={pids[0]}")


def failed_sign_in():
    # Real sign-ins that fail, with marker strings in the user name, the password and the server address (also as
    # user info). Nothing typed may come back in the error sentence, in the app's log or in the stored preferences:
    # messages of the network layer can contain the address, and server answers anything. Only the CI server's
    # throwaway account is involved; logcat and screenshots of this step are artifacts.
    user, password, path = "mkuser7q2", "mkpass9x4", "mkpath3w8"
    markers = (user, password, path)
    server_label = "Server URL (empty = AnkiWeb)"
    stored_before = app_prefs("sync_auth")

    def open_form():
        # Fresh each time, so the list starts at the top: scroll_to only scrolls down to find a field.
        open_settings(r"^Sync")
        tap(scroll_to(r"^Server & account$"))

    open_form()
    # The form is prefilled with the built-in account's server: the CI sync server as the watch reaches it.
    ci_server = form_field(server_label)[0]
    if not ci_server.startswith("http://"):
        raise Failure(f"the server field shows {ci_server!r}, want the built-in CI server")
    wrong_credentials = r"^Wrong user name or password\.$"
    attempts = (
        # (what, server address, sentence, class, whether the password stays in the field)
        ("wrong password at the CI server", ci_server, wrong_credentials, "WRONG_CREDENTIALS", False),
        ("unreachable server", f"http://127.0.0.1:1/{path}/",
         r"^Could not reach the server\. Check the address, connection and certificate\.$", "NO_CONNECTION", False),
        # The manual form accepts user info (HTTP Basic auth, e.g. for a proxy); the CI server ignores it.
        ("user info in the address", f"http://{user}:{password}@{ci_server.split('://', 1)[1]}",
         wrong_credentials, "WRONG_CREDENTIALS", False),
        # Refused before anything is sent, so the password stays.
        ("dot segment in the path", f"{ci_server.rstrip('/')}/{path}/../",
         r"^The server address is not valid\. Check it and try again\.$", "BAD_ADDRESS", True),
    )
    for i, (what, server, sentence, error_class, keeps_password) in enumerate(attempts):
        if i:
            open_form()
        sh("logcat -c")
        type_into(server_label, server)
        type_into("User", user)
        type_into("Password", password, masked=True)
        tap(scroll_to(r"^Sign in$"))
        wait_for(sentence, timeout=90)
        for node in ui_tree().iter("node"):
            # The server and user fields still show what was typed; everything else must not.
            if node.get("class") == "android.widget.EditText":
                continue
            shown = node.get("text", "") + " " + node.get("content-desc", "")
            if any(m in shown for m in markers):
                raise Failure(f"{what}: the screen shows a marker in {shown.strip()!r}")
        want_password = "\u2022" * len(password) if keeps_password else ""
        if (field := form_field("Password")[0]) != want_password:
            raise Failure(f"{what}: the password field shows {field!r} after the failed sign-in, want {want_password!r}")
        log = app_log()
        if f"sign-in failed: {error_class} (" not in log:
            raise Failure(f"{what}: no log line 'sign-in failed: {error_class}'; Wristcards log: "
                          f"{sh('logcat -d -s Wristcards:*')[-800:]!r}")
        if found := [m for m in markers if m in log]:
            lines = [line for line in log.splitlines() if any(m in line for m in found)]
            raise Failure(f"{what}: the app's log contains the markers {found}: {lines[:5]!r}")
        prefs = app_prefs()
        if found := [m for m in markers if m in prefs]:
            raise Failure(f"{what}: the stored preferences contain the markers {found}")
        if app_prefs("sync_auth") != stored_before:
            raise Failure(f"{what}: the stored account changed after a failed sign-in")


def endpoint_switch_refused():
    # A server that moves the sync to another address (HTTP 308 on the sync's first request, which the core follows
    # to any host): the sync fails with a sentence saying so, the stored address stays, and the log has only the
    # class. The other address is the CI server on its own port: another server for the app, while the data stays
    # in CI. Sign-ins go through to the CI server. Afterwards the account is the CI server again.
    server_label = "Server URL (empty = AnkiWeb)"
    stopped = r"^The server tried to move the sync to another address\. Sync stopped\.$"

    def sign_in(server):
        open_settings(r"^Sync")
        tap(scroll_to(r"^Server & account$"))
        type_into(server_label, server)
        type_into("User", USER)
        type_into("Password", PASSWORD, masked=True)
        tap(scroll_to(r"^Sign in$"))
        end = time.time() + 90
        while f'name="endpoint">{server}<' not in app_prefs("sync_auth"):
            if time.time() > end:
                raise Failure(f"no account with the server {server!r} stored; visible: {[n[0] for n in ui() if n[0]]}")
            time.sleep(1)

    open_settings(r"^Sync")
    tap(scroll_to(r"^Server & account$"))
    ci_server = form_field(server_label)[0]
    watch_host = urllib.parse.urlsplit(ci_server).hostname
    redirector, port = sync_redirect.start(ENDPOINT, ci_server)
    moving = f"http://{watch_host}:{port}/"
    try:
        sign_in(moving)
        for attempt in ("first sync", "second sync"):
            sh("logcat -c")
            start()
            if sync_outcome():
                raise Failure(f"{attempt}: the sync succeeded although the server moved it to another address")
            wait_for(stopped)
            if f'name="endpoint">{moving}<' not in (stored := app_prefs("sync_auth")):
                found = re.search(r'name="endpoint">([^<]*)<', stored)
                raise Failure(f"{attempt}: the stored server is {found and found.group(1)!r}, want {moving!r}")
            log = sh("logcat -d -s Wristcards:*")
            if "sync stopped: endpoint switch refused" not in log:
                raise Failure(f"{attempt}: no log line 'sync stopped: endpoint switch refused'; log: {log[-800:]!r}")
            if found := [a for a in (f":{port}", ci_server, watch_host) if a in log]:
                raise Failure(f"{attempt}: the app's log names the addresses {found}")
    finally:
        redirector.shutdown()
        sign_in(ci_server)
        start()
        if not sync_outcome():
            raise Failure(f"sync with the CI server failed after signing in again; visible: {[n[0] for n in ui() if n[0]]}")


def absent(pattern, seconds=3, desc=False):
    """Fails if a node matching `pattern` shows up within `seconds`."""
    end = time.time() + seconds
    while time.time() < end:
        for node in ui():
            if re.search(pattern, node[1] if desc else node[0]):
                raise Failure(f"{pattern!r} is shown")
        time.sleep(0.5)


DECK_TIP = r"^Tap a deck to study"
SWIPE_TIP = r"^Swipe to grade"
BACK_TIP = r"^Swipe from the left edge"
BUTTONS_TIP = r"^Customize these buttons"
COMPLICATION_TIP = r"^Due cards on your watch face"
EXIT_TOAST = r"^Go back once more to exit"


def tip_up(pattern):
    """Waits for a tip and past its grace time: touches right after a tip appears are swallowed (TipOverlay)."""
    node = wait_for(pattern)
    time.sleep(0.6)
    return node


def first_deck_row():
    """Center of the first deck row of the deck list (the node right after the sync line), with all tips seen."""
    set_tips()
    start()
    wait_for(r"Geography")
    found = ui()
    for i, node in enumerate(found):
        if re.search(r"Sync", node[0]):
            for after in found[i + 1:]:
                if after[0].strip():
                    return after
    raise Failure("no deck row after the sync line")


def tips_first_once():
    # As after installing: the first tip is on the deck list. Closed by a tap, it does not come back.
    try:
        set_tips(None)
        start()
        tip = tip_up(DECK_TIP)
        absent(r"^Geography$", seconds=1)  # the list below is hidden from the UI tree while the tip is up
        tap(tip)
        wait_for(r"Geography")
        absent(DECK_TIP)
        # A new visit of the deck list. On Wear OS the complication tip may come now (the start synced); it is
        # another tip, so it is fine here.
        start()
        wait_for(r"Geography|^Due cards on your watch face")
        absent(DECK_TIP)
    finally:
        set_tips()


def tip_tap_stays_on_tip():
    # A tap on the swipe tip right where a rating button is only closes the tip: nothing is graded.
    try:
        # Where "Good" is on the answer side, taken without tips (closed again without grading).
        set_tips()
        start("Spanish")
        wait_for(r".")
        sh("input tap 227 180")
        good = wait_for(r"^Good")
        before, _ = device_revlog()
        set_tips(unseen=("swipe",))
        start("Spanish")
        wait_for(r".")
        sh("input tap 227 180")
        tip_up(SWIPE_TIP)
        absent(r"^Again", seconds=1)
        tap(good)
        wait_for(r"^Again")  # the buttons are back, the answer is still there
        absent(SWIPE_TIP, seconds=1)
        expect_reviews(before, "the tap on the tip grades nothing")
        # Same on the tip about these buttons, which keeps them in view.
        set_tips(unseen=("buttons",))
        start("Spanish")
        wait_for(r".")
        sh("input tap 227 180")
        tip_up(BUTTONS_TIP)
        tap(good)
        wait_for(r"^Again")
        absent(BUTTONS_TIP, seconds=1)
        expect_reviews(before, "the tap on the tip about the buttons grades nothing")
        # Same on the question side: a tap on the back tip neither reveals the answer nor goes back.
        set_tips(unseen=("back",))
        start("Spanish")
        tip_up(BACK_TIP)
        sh("input tap 227 180")
        absent(r"^Swipe from the left edge", seconds=2)
        absent(r"^Again", seconds=2)
        absent(r"^Geography$", seconds=1)
        # The tip is gone: the same tap now reveals the answer.
        sh("input tap 227 180")
        wait_for(r"^Again")
    finally:
        set_tips()


LABELS_QUESTION = r"^What should the buttons show"


def labels_question():
    # After three ratings the app asks once what the buttons should show; the bar's height follows from the answer.
    above_bar = (0.2, 0.62)
    try:
        # Not yet counted enough: the third rating brings the question, ahead of the next card.
        set_settings()
        set_tips(unseen=("labels",), ratings=2)
        start("Spanish")
        wait_for(r".")
        absent(LABELS_QUESTION, seconds=2)
        sh("input tap 227 180")
        tap(wait_for(r"^Good, "))
        tip_up(LABELS_QUESTION)
        tap(scroll_to(r"^Times only$", band=above_bar))
        expect_stored('<int name="gradeBarHeight" value="26" />')
        expect_stored('<boolean name="showButtonLabels" value="false" />')
        # The last answer: no labels, and the colours fade.
        tap(scroll_to(r"^Colors only$", band=above_bar))
        expect_stored('<int name="gradeBarFade" value="80" />')
        expect_stored('<boolean name="showIntervals" value="false" />')
        # The page stays open to compare; the answer of before brings its height back.
        for _ in range(3):
            sh(f"input swipe {SIZE // 2} {SIZE // 4} {SIZE // 2} {int(SIZE * 0.6)} 300")
        tap(scroll_to(r"^Words and times$", band=above_bar))
        expect_stored('<int name="gradeBarHeight" value="30" />')
        expect_stored('<int name="gradeBarFade" value="0" />')
        tap(scroll_to(r"^Done$", band=above_bar))
        absent(LABELS_QUESTION, seconds=2)
        # Asked once only, also with the bar as it came.
        start("Spanish")
        wait_for(r".")
        absent(LABELS_QUESTION)
        # Back closes it too and changes nothing.
        set_settings()
        set_tips(unseen=("labels",))
        start("Spanish")
        tip_up(LABELS_QUESTION)
        sh("input keyevent BACK")
        absent(LABELS_QUESTION, seconds=2)
        if "gradeBarHeight" in app_prefs("settings"):
            raise Failure("closing the question has changed the settings")
        # Not for someone who has set the bar up already.
        set_settings('<int name="gradeBarHeight" value="35" />')
        set_tips(unseen=("labels",))
        start("Spanish")
        wait_for(r".")
        absent(LABELS_QUESTION)
    finally:
        set_tips()
        set_settings()


def tips_shown_again():
    # Settings > "Show tips again" brings the first tip back on the deck list.
    try:
        set_tips()
        start()
        wait_for(r"Geography")
        tap(scroll_to(r"Settings$"))
        wait_for(r"^Cards$")
        tap(scroll_to(r"^Show tips again"))
        wait_for(r"Tips will show again")
        sh("input keyevent BACK")
        wait_for(DECK_TIP)
    finally:
        set_tips()


def no_swipe_tip_without_swipes():
    # Both swipes off: the answer shows no swipe tip, just the buttons.
    try:
        adb("shell", "cat > /data/local/tmp/flow-settings-noswipe.xml; chmod 644 /data/local/tmp/flow-settings-noswipe.xml",
            input_text="<?xml version='1.0' encoding='utf-8' standalone='yes' ?>"
                       "<map><boolean name=\"cellularSync\" value=\"true\" />"
                       "<int name=\"ratedNoteSeconds\" value=\"30\" />"
                       "<string name=\"swipeLeft\">NONE</string><string name=\"swipeRight\">NONE</string></map>")
        set_tips(unseen=("swipe",))
        sh(f"run-as {PKG} sh -c 'cp /data/local/tmp/flow-settings-noswipe.xml shared_prefs/settings.xml'")
        start("Spanish")
        wait_for(r".")
        sh("input tap 227 180")
        wait_for(r"^Again")
        absent(SWIPE_TIP)
    finally:
        sh(f"am force-stop {PKG}")
        sh(f"run-as {PKG} sh -c 'cp /data/local/tmp/flow-settings.xml shared_prefs/settings.xml'")
        set_tips()


def swipe_on_swipe_tip_grades_once():
    # The swipe the tip shows closes it and grades, through the normal swipe path, exactly once.
    try:
        before, _ = device_revlog()
        set_tips(unseen=("swipe",))
        start("Spanish")
        wait_for(r".")
        sh("input tap 227 180")
        tip_up(SWIPE_TIP)
        sh("input swipe 230 200 445 200 150")  # right from the middle: Good
        absent(SWIPE_TIP, seconds=2)
        expect_one_more(before, 3)
    finally:
        set_tips()


def set_settings(entries="", note_seconds=30):
    """The app's settings: those of the other steps plus `entries` (XML). The app is stopped first. The rating
    page cannot show a note duration that it does not offer, like the 30 s here."""
    adb("shell", "cat > /data/local/tmp/flow-settings-rating.xml; chmod 644 /data/local/tmp/flow-settings-rating.xml",
        input_text="<?xml version='1.0' encoding='utf-8' standalone='yes' ?>"
                   "<map><boolean name=\"cellularSync\" value=\"true\" />"
                   f"<int name=\"ratedNoteSeconds\" value=\"{note_seconds}\" />" + entries + "</map>")
    sh(f"am force-stop {PKG}")
    sh(f"run-as {PKG} sh -c 'cp /data/local/tmp/flow-settings-rating.xml shared_prefs/settings.xml'")


def expect_one_more(before, ease):
    expect_reviews(before + 1, "want exactly one more", ease)


def chosen_buttons():
    # Only the chosen ratings are there, in the chosen order, and a tap gives the rating that is written there.
    try:
        before, _ = device_revlog()
        set_settings('<string name="gradeButtons">EASY,AGAIN</string>')
        start("Spanish")
        wait_for(r".")
        sh("input tap 227 180")
        again = wait_for(r"^Again")
        easy = wait_for(r"^Easy")
        if easy[2][0] >= again[2][0]:
            raise Failure(f"Easy is at x={easy[2][0]}, Again at x={again[2][0]}; want Easy on the left")
        others = [n[0] for n in ui() if re.search(r"^(Hard|Good)", n[0])]
        if others:
            raise Failure(f"buttons shown that were not chosen: {others}")
        tap(again)
        wait_for(r"^Undo$", timeout=5, desc=True)
        expect_one_more(before, 1)
    finally:
        set_settings()


def expect_nodes_apart(settings):
    """Fails if the rectangles of the four rating buttons overlap on an answer with these settings."""
    set_settings(settings)
    start("Spanish")
    wait_for(r".")
    sh("input tap 227 180")
    wait_for(r"^Again")
    found = [(n.get("text"), tuple(map(int, re.findall(r"\d+", n.get("bounds")))))
             for n in ui_tree().iter("node") if re.search(r"^(Again|Hard|Good|Easy)", n.get("text", ""))]
    if len(found) != 4:
        raise Failure(f"want four rating buttons, got {found}")
    for i, (name, a) in enumerate(found):
        for other, b in found[i + 1:]:
            if a[0] < b[2] and b[0] < a[2] and a[1] < b[3] and b[1] < a[3]:
                raise Failure(f"{name} {a} overlaps {other} {b}")


def rating_nodes_apart():
    # Screen readers find a button by its rectangle. On the arc of the thinnest bar the rectangles come closest.
    try:
        expect_nodes_apart('<int name="gradeBarHeight" value="24" />')
    finally:
        set_settings()


ROUND_STYLE = '<string name="gradeStyle">ROUND</string>'


def round_nodes_apart():
    # The same for the round buttons: the smallest are closest together, most of all far from the edge, the largest reach
    # furthest up, and the largest tap area must not make the rectangles grow into each other.
    try:
        for size, distance in ((32, 0), (60, 0), (32, 24)):
            expect_nodes_apart(f'{ROUND_STYLE}<int name="roundButtonSize" value="{size}" />'
                               f'<int name="roundButtonDistance" value="{distance}" />'
                               '<int name="roundButtonTapExtra" value="24" />')
    finally:
        set_settings()


def round_buttons_rate():
    # A tap on a round button gives its rating, and so does one in the invisible room above it.
    size, extra = 40, 20
    try:
        before, _ = device_revlog()
        set_settings(f'{ROUND_STYLE}<int name="roundButtonSize" value="{size}" />'
                     f'<int name="roundButtonTapExtra" value="{extra}" />')
        start("Spanish")
        wait_for(r".")
        sh("input tap 227 180")
        good, easy = wait_for(r"^Good"), wait_for(r"^Easy")
        # Separate buttons on an arc, not the bar: the outer one is higher.
        if easy[2][1] >= good[2][1]:
            raise Failure(f"Easy is at y={easy[2][1]}, Good at y={good[2][1]}; want Easy higher up")
        tap(good)
        wait_for(r"^Undo$", timeout=5, desc=True)
        expect_one_more(before, 3)
        start("Spanish")
        wait_for(r".")
        sh("input tap 227 180")
        x, y = wait_for(r"^Good")[2]
        above = y - (size + extra)  # 2 px per dp: half the button and half the room above it
        sh(f"input tap {x} {above}")
        wait_for(r"^Undo$", timeout=5, desc=True)
        expect_one_more(before + 1, 3)
    finally:
        set_settings()


def image_above_thin_bar():
    # With a larger tap area the bar takes taps from further up than it is drawn. An image there still opens and
    # nothing is graded.
    x, y = 268, 364  # over "Good", in the room above the bar, which is drawn 24 dp high
    try:
        before, _ = device_revlog()
        # The answer is too short to reach the bar: more lines above the image, in the app's collection only.
        db = device_db()
        changed = db.execute("update notes set flds = replace(flds, '≈', 'one<br>two<br>three<br>≈')"
                             " where flds like 'Speed of light%'").rowcount
        db.commit()
        db.close()
        if changed != 1:
            raise Failure(f"{changed} notes about the speed of light, want 1")
        adb("push", os.path.join(TMP, "device.anki2"), "/data/local/tmp/flow-collection.anki2")
        sh(f"chmod 644 /data/local/tmp/flow-collection.anki2; run-as {PKG} sh -c 'rm -f files/collection.anki2-wal"
           f" files/collection.anki2-shm; cp /data/local/tmp/flow-collection.anki2 files/collection.anki2'")
        set_settings('<string name="fontSize">LARGE</string><int name="gradeBarHeight" value="24" />'
                     '<int name="gradeTapExtra" value="24" />')
        start("Physics")
        wait_for(r"inertia")
        sh("input tap 227 180")
        tap(wait_for(r"^Good"))
        expect_one_more(before, 3)
        start("Physics")
        wait_for(r"^Speed of light")  # the next card has an image on its answer
        sh("input tap 227 180")
        wait_for(r"^Image$", desc=True)
        bounds = [tuple(map(int, re.findall(r"\d+", n.get("bounds")))) for n in ui_tree().iter("node")
                  if n.get("content-desc") == "Image"][0]
        # The UI tree shows a low image as 48 dp high; this one is drawn 40 dp high in the middle of that.
        if not (bounds[0] < x < bounds[2] and bounds[1] + 8 < y < bounds[3] - 8):
            raise Failure(f"the image {bounds} does not reach the tap at {x},{y}; the step proves nothing")
        sh(f"input tap {x} {y}")
        wait_for(r"^✕$", timeout=5)  # the enlarged image
        expect_reviews(before + 1, "the tap on the image grades nothing")
    finally:
        set_settings()


def no_buttons():
    # No buttons at all: the answer comes without them. ci/swipe_test.py has the double tap that grades it.
    # Which card is up depends on how long the steps before took: a card graded there is due again after minutes.
    db = device_db()
    answers = {front: re.sub(r"<[^>]+>", "", back)
               for front, back in (row[0].split("\x1f")[:2] for row in db.execute(
                   "select distinct n.flds from notes n join cards c on c.nid = n.id join decks d on d.id = c.did"
                   " where hex(d.name) like '%' || hex('Spanish')"))}
    db.close()
    try:
        set_settings('<string name="gradeButtons"></string><string name="doubleTap">GOOD</string>'
                     '<string name="swipeLeft">NONE</string><string name="swipeRight">NONE</string>')
        start("Spanish")
        question = wait_for("^(" + "|".join(map(re.escape, answers)) + ")$")[0]
        sh("input tap 227 180")
        wait_for("^" + re.escape(answers[question]))
        absent(r"^(Again|Hard|Good|Easy)", seconds=3)
    finally:
        set_settings()


def expect_stored(entry):
    """Waits until `entry` (a piece of the XML) is in the app's stored settings."""
    end = time.time() + 10
    # While Android replaces the file, it is missing for a moment: app_prefs reads that as empty, not as an error.
    while entry not in (stored := app_prefs("settings")):
        if time.time() > end:
            raise Failure(f"{entry!r} is not stored; settings: {stored}")
        time.sleep(1)


def rating_bar_settings():
    # The pages show the bar itself and change it at once. The rows are tapped above the bar.
    above_bar = (0.2, 0.62)
    try:
        set_settings(note_seconds=5)
        open_settings(r"^Rating$")
        tap(scroll_to(r"^Answer buttons$"))
        wait_for(r"^Again, ")  # a button of the bar, not the row "Again"
        tap(scroll_to(r"^All off$", band=above_bar))
        absent(r"^(Again|Hard|Good|Easy), ", seconds=1)
        for name in ("Good", "Again"):
            # "Again" is above "Good", and scroll_to looks for a hidden row further down only.
            for _ in range(3):
                sh(f"input swipe {SIZE // 2} {SIZE // 4} {SIZE // 2} {int(SIZE * 0.6)} 300")
            tap(scroll_to(f"^{name}$", band=above_bar))
            wait_for(f"^{name}, ")
        good, again = wait_for(r"^Good, "), wait_for(r"^Again, ")
        if good[2][0] >= again[2][0]:
            raise Failure("the button switched on first is not the left one")
        expect_stored('<string name="gradeButtons">GOOD,AGAIN</string>')
        sh("input keyevent BACK")
        tap(scroll_to(r"^Button height$"))
        wait_for(r"^30 dp$")
        tap(wait_for(r"^Higher$", desc=True))
        wait_for(r"^31 dp$")
        for _ in range(2):
            tap(wait_for(r"^Lower$", desc=True))
        wait_for(r"^29 dp$")
        expect_stored('name="gradeBarHeight" value="29"')
        sh("input keyevent BACK")
        tap(scroll_to(r"^Tap area$"))
        wait_for(r"^\+14 dp$")
        for value in (15, 16):
            tap(wait_for(r"^Larger$", desc=True))
            wait_for(rf"^\+{value} dp$")
        tap(wait_for(r"^Smaller$", desc=True))
        wait_for(r"^\+15 dp$")
        expect_stored('name="gradeTapExtra" value="15"')
        sh("input keyevent BACK")
        set_transparency("gradeBarTransparency", 10)
    finally:
        set_settings()


def set_transparency(key, first):
    """From the rating page: 5 % steps from the default `first`, two up and one back, stored under `key`."""
    tap(scroll_to(r"^Transparency$"))
    wait_for(f"^{first}%$")
    for name, value in (("Larger", first + 5), ("Larger", first + 10), ("Smaller", first + 5)):
        tap(wait_for(f"^{name}$", desc=True))
        wait_for(f"^{value}%$")
    expect_stored(f'name="{key}" value="{first + 5}"')


def round_button_settings():
    # The style page changes the buttons below at once, each value has its page, and the bar's height survives.
    above_buttons = (0.2, 0.62)
    try:
        set_settings('<int name="gradeBarHeight" value="33" />', note_seconds=5)
        open_settings(r"^Rating$")
        # The fade belongs to the bar: its page goes with it, and the value stays.
        tap(scroll_to(r"^Fade inwards$"))
        wait_for(r"^0%$")
        for value in (10, 20):
            tap(wait_for(r"^Larger$", desc=True))
            wait_for(f"^{value}%$")
        expect_stored('name="gradeBarFade" value="20"')
        sh("input keyevent BACK")
        wait_for(r"^Fade inwards$")
        # Button style is further up, and scroll_to looks for a hidden row further down only.
        open_settings(r"^Rating$")
        tap(scroll_to(r"^Button style$"))
        bar = wait_for(r"^Good, ")
        tap(scroll_to(r"^Round buttons$", band=above_buttons))
        expect_stored(ROUND_STYLE)
        expect_stored('name="gradeBarFade" value="20"')
        if wait_for(r"^Good, ")[2] == bar[2]:
            raise Failure(f"the buttons did not change with their style; Good is still at {bar[2]}")
        sh("input keyevent BACK")
        absent(r"^Fade inwards$", seconds=1)
        # What is on the buttons is one choice; screen readers get word and time whatever is drawn.
        for option, word, time_, symbol in (("Times only", "false", "true", "true"), ("Colors only", "false", "false", "false"),
                                            ("Words and times", "true", "true", "true")):
            open_settings(r"^Rating$")
            tap(scroll_to(r"^Button labels$"))
            wait_for(r"^Good, ")
            # The page opens at the chosen row, and scroll_to looks for a hidden row further down only.
            for _ in range(3):
                sh(f"input swipe {SIZE // 2} {SIZE // 4} {SIZE // 2} {int(SIZE * 0.6)} 300")
            tap(scroll_to(f"^{option}$", band=above_buttons))
            for key, value in (("showButtonLabels", word), ("showIntervals", time_), ("showButtonSymbols", symbol)):
                expect_stored(f'name="{key}" value="{value}"')
            wait_for(r"^Good, ")
        sh("input keyevent BACK")
        for row, unit, first, less, more, key in (
                (r"^Button size$", "", 40, "Smaller", "Larger", "roundButtonSize"),
                (r"^Distance to edge$", "", 4, "Smaller", "Larger", "roundButtonDistance"),
                (r"^Tap area$", r"\+", 4, "Smaller", "Larger", "roundButtonTapExtra")):
            tap(scroll_to(row))
            wait_for(rf"^{unit}{first} dp$")
            tap(wait_for(f"^{more}$", desc=True))
            wait_for(rf"^{unit}{first + 1} dp$")
            for value in (first, first - 1):
                tap(wait_for(f"^{less}$", desc=True))
                wait_for(rf"^{unit}{value} dp$")
            expect_stored(f'name="{key}" value="{first - 1}"')
            sh("input keyevent BACK")
        set_transparency("roundButtonTransparency", 0)
        # Back to the bar, from a fresh start: it has the height it had, and the round buttons keep their values.
        open_settings(r"^Rating$")
        tap(scroll_to(r"^Button style$"))
        tap(scroll_to(r"^Edge bar$", band=above_buttons))
        expect_stored('<string name="gradeStyle">BAR</string>')
        sh("input keyevent BACK")
        tap(scroll_to(r"^Button height$"))
        wait_for(r"^33 dp$")
        for key, value in (("roundButtonSize", 39), ("roundButtonDistance", 3), ("roundButtonTapExtra", 3),
                           ("gradeBarTransparency", 10), ("roundButtonTransparency", 5)):
            expect_stored(f'name="{key}" value="{value}"')
    finally:
        set_settings()


def complication_tip_button():
    # "Got it" on the watch face tip closes it at the first touch, for good.
    if "android.hardware.type.watch" not in sh("pm list features"):
        raise Skip("the watch face tip is for Wear OS only")
    try:
        set_tips(unseen=("complication",), synced=True)
        start()
        tip_up(COMPLICATION_TIP)
        finger_tap(wait_for(r"^Got it$"))
        wait_for(r"Geography", timeout=5)
        start()
        wait_for(r"Geography")
        absent(COMPLICATION_TIP, seconds=3)
    finally:
        set_tips()


def tip_ringed():
    """Whether the tip on screen rings its target (TipOverlay tags itself tip_ringed / tip for the tests)."""
    ids = {n.get("resource-id", "") for n in ui_tree().iter("node")}
    if "tip_ringed" in ids:
        return True
    if "tip" in ids:
        return False
    raise Failure(f"no tip overlay in the UI tree; resource ids: {sorted(i for i in ids if i)[:20]}")


def tip_ring_tap_opens_deck():
    # A tap on the ringed deck closes the tip and opens the deck, as tapping it does without the tip. Where the
    # display leaves no room for the ring next to the deck, the tip has none, and the same tap only closes it.
    try:
        row = first_deck_row()
        set_tips(unseen=("decks",))
        start()
        tip_up(DECK_TIP)
        ringed = tip_ringed()
        tap(row)
        if ringed:
            wait_for(r"Tap to show answer|^Back to decks$|^Swipe from the left edge")
            absent(r"^Geography$", seconds=1)
        else:
            wait_for(r"Geography")
        absent(DECK_TIP, seconds=1)
    finally:
        set_tips()


def back_on_tips():
    # Back on the deck-list tip only closes it: the app stays, without the "go back once more" note.
    try:
        set_tips(unseen=("decks",))
        start()
        tip_up(DECK_TIP)
        sh("input keyevent BACK")
        wait_for(r"Geography")
        absent(DECK_TIP, seconds=1)
        absent(EXIT_TOAST, seconds=1)
        # Back on the swipe tip only closes it: the answer stays.
        set_tips(unseen=("swipe",))
        start("Spanish")
        wait_for(r".")
        sh("input tap 227 180")
        tip_up(SWIPE_TIP)
        sh("input keyevent BACK")
        wait_for(r"^Again")
        absent(SWIPE_TIP, seconds=1)
        absent(r"^Geography$", seconds=1)
        # The back tip is about going back: back closes it and goes back to the deck list.
        set_tips(unseen=("back",))
        start("Spanish")
        tip_up(BACK_TIP)
        sh("input keyevent BACK")
        wait_for(r"Geography")
    finally:
        set_tips()


def long_press():
    """A finger resting on the card. Not on its rating buttons: what is held there is graded, as by a tap."""
    sh("input swipe 227 180 227 180 900")


def french(note_seconds=30):
    """Opens the French deck, which only the steps about the card menu use, and returns the question on top."""
    set_settings(note_seconds=note_seconds)
    start("French")
    return wait_for(r"^(the cat|good morning|the book)$")[0]


def card_state(question):
    """(flag, queue, tags of the note) of the card with this question in the app's collection; the app is stopped."""
    db = device_db()
    flags, queue, tags = db.execute("select c.flags & 7, c.queue, n.tags from cards c join notes n on n.id = c.nid"
                                    " where n.flds like ?", (question + "\x1f%",)).fetchone()
    db.close()
    return flags, queue, tags.split()


def card_menu_only_opens():
    # A long press opens the menu and does nothing else: the question stays a question, the answer is not graded.
    before, _ = device_revlog()
    try:
        question = french()
        long_press()
        for label in ("Flag", "Mark", "Bury", "Suspend"):
            wait_for(f"^{label}$", timeout=5)
        absent(r"^Again", seconds=1)
        sh("input keyevent BACK")
        wait_for(f"^{question}$", timeout=5)
        absent(r"^Again|^Suspend$", seconds=1)
        sh("input tap 227 180")
        wait_for(r"^Again")
        long_press()
        wait_for(r"^Suspend$", timeout=5)
        # A swipe that would grade the answer does nothing while the menu is open.
        sh("input swipe 400 215 120 215 150")
        time.sleep(1)
        wait_for(r"^Suspend$", timeout=5)
        sh("input keyevent BACK")
        wait_for(r"^Again", timeout=5)
        absent(r"^Undo$", seconds=1, desc=True)
        expect_reviews(before, "the card menu grades nothing")
    finally:
        set_settings()


def flag_and_mark():
    # Both are saved in the collection, and the card keeps its place and its side.
    try:
        question = french()
        sh("input tap 227 180")
        wait_for(r"^Again")
        long_press()
        tap(wait_for(r"^Flag$", timeout=5))
        tap(wait_for(r"^Green$", timeout=5, desc=True))
        wait_for(r"^Flag: Green$", timeout=5, desc=True)
        wait_for(r"^Again", timeout=5)
        long_press()
        tap(wait_for(r"^Mark$", timeout=5))
        wait_for(r"^Marked$", timeout=5)
        flag, queue, tags = card_state(question)
        if flag != 3 or queue < 0 or "marked" not in tags:
            raise Failure(f"want flag 3 and the tag marked, got flag {flag}, queue {queue}, tags {tags}")
        # The other way round, after a restart.
        if (again := french()) != question:
            raise Failure(f"flag and mark moved the card: {again!r} is on top, not {question!r}")
        wait_for(r"^Flag: Green$", timeout=5, desc=True)
        long_press()
        tap(wait_for(r"^Marked$", timeout=5))
        wait_for(r"^Mark$", timeout=5)
        tap(wait_for(r"^Flag$", timeout=5))
        tap(wait_for(r"^Remove$", timeout=5))
        wait_for(f"^{question}$", timeout=5)
        absent(r"^Flag: ", seconds=1, desc=True)
        flag, _, tags = card_state(question)
        if flag or "marked" in tags:
            raise Failure(f"want no flag and no tag marked, got flag {flag}, tags {tags}")
    finally:
        set_settings()


def undo_only_what_it_names():
    # A flag or mark set after a rating is the collection's last step then: the pill must go, or it would undo that.
    try:
        for change in ("flag", "mark"):
            before, _ = device_revlog()
            french()
            sh("input tap 227 180")
            tap(wait_for(r"^Good"))
            wait_for(r"^Undo$", timeout=5, desc=True)
            question = wait_for(r"^(the cat|good morning|the book)$", timeout=5)[0]
            long_press()
            if change == "flag":
                tap(wait_for(r"^Flag$", timeout=5))
                tap(wait_for(r"^Red$", timeout=5, desc=True))
                wait_for(r"^Flag: Red$", timeout=5, desc=True)
            else:
                tap(wait_for(r"^Mark$", timeout=5))
                wait_for(r"^Marked$", timeout=5)
                sh("input keyevent BACK")
                wait_for(f"^{question}$", timeout=5)
            absent(r"^Undo$", seconds=1, desc=True)
            expect_one_more(before, 3)
            flag, _, tags = card_state(question)
            if (flag != 1) if change == "flag" else ("marked" not in tags):
                raise Failure(f"the {change} on {question!r} is gone: flag {flag}, tags {tags}")
    finally:
        set_settings()


def bury_and_suspend():
    # Undo brings the card back on the side it was on. Without it the card leaves the queue, and nothing is graded.
    before, _ = device_revlog()
    try:
        for action, note, queue in (("Bury", "Buried", -3), ("Suspend", "Suspended", -1)):
            question = french()
            sh("input tap 227 180")
            wait_for(r"^Again")
            long_press()
            tap(wait_for(f"^{action}$", timeout=5))
            wait_for(f"^{note}$", timeout=5)
            absent(f"^{question}$", seconds=1)
            tap(wait_for(r"^Undo$", timeout=5, desc=True))
            wait_for(r"^Again", timeout=5)
            if (state := card_state(question))[1] < 0:
                raise Failure(f"undo of {action} left {question!r} out of the queue: {state}")
            if (again := french()) != question:
                raise Failure(f"after undo of {action} {again!r} is on top, not {question!r}")
            long_press()
            tap(wait_for(f"^{action}$", timeout=5))
            wait_for(f"^{note}$", timeout=5)
            if (state := card_state(question))[1] != queue:
                raise Failure(f"{action}: want queue {queue} for {question!r}, got {state}")
        expect_reviews(before, "bury and suspend grade nothing")
    finally:
        set_settings()


def button_wizard():
    # Every step with a choice; stored only at the end, and back goes one step back. The arrows are called what they lead to.
    def next_step(shows):
        tap(wait_for(r"^Next$"))
        wait_for(shows)

    def choose(option):
        tap(wait_for(f"^{option}$", desc=True))
        wait_for(f"^{option}$")

    try:
        set_settings()
        open_settings(r"^Rating$")
        tap(wait_for(r"^Set up buttons$"))
        wait_for(r"^Step 1 of 5$")
        next_step(r"^Step 2 of 5$")
        choose("None, swipe only")
        wait_for(r"^Step 2 of 2$")
        absent(r"^Good, ", seconds=1)
        choose(r"Again\s· Good")
        wait_for(r"^Good, ")
        next_step(r"^Step 3 of 5$")
        sh("input keyevent BACK")
        wait_for(r"^Step 2 of 5$")
        next_step(r"^Step 3 of 5$")
        choose("Words only")
        choose("Times only")
        next_step(r"^Step 4 of 5$")
        choose("Large")
        next_step(r"^Step 5 of 5$")
        choose("See-through")
        tap(wait_for(r"^Done$"))
        wait_for(r"^Set up buttons$")
        for stored in ('<string name="gradeButtons">AGAIN,GOOD</string>', '<int name="gradeBarHeight" value="34" />',
                       '<int name="gradeTapExtra" value="10" />', '<int name="gradeBarTransparency" value="45" />',
                       '<boolean name="showButtonLabels" value="false" />'):
            expect_stored(stored)
    finally:
        set_settings()


def undo_from_menu():
    # The pill is gone after a second; the card menu still has undo, also with the next answer on screen, once.
    try:
        before, _ = device_revlog()
        question = french(note_seconds=1)
        long_press()
        wait_for(r"^Suspend$", timeout=5)
        absent(r"^Undo$", seconds=1, desc=True)
        sh("input keyevent BACK")
        wait_for(f"^{question}$", timeout=5)
        sh("input tap 227 180")
        tap(wait_for(r"^Good"))
        absent(f"^{question}$", seconds=3)
        absent(r"^Undo$", seconds=1, desc=True)
        sh("input tap 227 180")
        wait_for(r"^Again")
        long_press()
        tap(wait_for(r"^Undo$", timeout=5, desc=True))
        # The rated card comes back on its answer side.
        wait_for({"the cat": "^le chat$", "good morning": "^bonjour$", "the book": "^le livre$"}[question], timeout=5)
        wait_for(r"^Again", timeout=5)
        long_press()
        wait_for(r"^Suspend$", timeout=5)
        absent(r"^Undo$", seconds=1, desc=True)
        expect_reviews(before, "after undo from the card menu")  # stops the app
    finally:
        set_settings()


def presets():
    # The answers of the question after three ratings, at the top of the rating settings; a height of one's own is none.
    try:
        set_settings('<int name="gradeBarHeight" value="35" />')
        open_settings(r"^Rating$")
        wait_for(r"^Custom$")
        tap(wait_for(r"^Presets$"))
        wait_for(r"^Good, ")
        tap(scroll_to(r"^Colors only$", band=(0.2, 0.62)))
        expect_stored('<int name="gradeBarFade" value="80" />')
        expect_stored('<int name="gradeBarHeight" value="26" />')
        sh("input keyevent BACK")
        wait_for(r"^Presets$")
        wait_for(r"^Colors only$")
    finally:
        set_settings()


def in_front():
    """True if the resumed activity is the app's; None while no activity is resumed, between two of them."""
    resumed = re.findall(r"ResumedActivity\S* *ActivityRecord\{[^}]*\}", sh("dumpsys activity activities"))
    return any(f" {PKG}/" in line for line in resumed) if resumed else None


def leaves_front(when, timeout=15):
    end = time.time() + timeout
    while in_front() is not False:
        if time.time() > end:
            raise Failure(f"the app is still in front {when}, or nothing is; visible: {[n[0] for n in ui() if n[0]]}")
        time.sleep(0.5)


def back_after_second_start():
    # The app list and the complication on the watch face start the app with different intents. Opened one way, left
    # with the home key and opened the other way, it must still be one screen: back leaves the app at the first press.
    app_list = f"am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000 -n {PKG}/.MainActivity"
    complication = f"am start -W -f 0x10000000 -n {PKG}/.MainActivity"  # as in DueComplication.kt
    for first, second, name in ((app_list, complication, "app list, then complication"),
                                (complication, app_list, "complication, then app list")):
        sh(f"am force-stop {PKG}")
        sh(f"{first} >/dev/null")
        wait_for(r"Geography")
        sh("input keyevent HOME")
        leaves_front(f"after the home key ({name})")
        sh(f"{second} >/dev/null")
        wait_for(r"Geography")
        sh("input keyevent BACK")
        leaves_front(f"after going back once ({name})")


def skip_all_tips():
    # "Skip all tips" on the first tip: no tip anywhere, also after a restart.
    try:
        set_tips(None)
        start()
        tip_up(DECK_TIP)
        # On a small or upright display the button may sit below the tip's text: scroll the text to it.
        skip = next((n for n in ui() if re.search(r"^Skip all tips", n[0])), None) or scroll_to(r"^Skip all tips")
        finger_tap(skip)
        wait_for(r"Geography")
        absent(DECK_TIP, seconds=1)
        start("Spanish")
        wait_for(r".")
        absent(BACK_TIP, seconds=2)
        sh("input tap 227 180")
        wait_for(r"^Again")
        absent(SWIPE_TIP, seconds=2)
        start()
        wait_for(r"Geography")
        absent(f"{DECK_TIP}|{COMPLICATION_TIP}", seconds=3)
    finally:
        set_tips()


def rotation():
    """Display rotation in quarter turns (0-3) as the window manager has it, and its lines of the dump for messages.
    The UI tree and screenshots are in rotated coordinates: they look the same whichever way up the display is."""
    out = sh("dumpsys window displays")
    lines = [line.strip() for line in out.splitlines() if line.strip().startswith(
        ("mCurrentAppOrientation=", "mRotation=", "mSupportAutoRotation=", "mUserRotationMode=", "mFixedToUserRotation="))]
    m = re.search(r"mRotation=(ROTATION_)?(\d+) mDeferredRotationPauseCount", out)
    if not m:
        raise Failure(f"no display rotation in dumpsys window displays; found {lines}")
    turn = int(m.group(2)) // 90 if m.group(1) else int(m.group(2))
    return turn, "; ".join(lines)


def expect_rotation(want, when, timeout=15):
    end = time.time() + timeout
    while (state := rotation())[0] != want:
        if time.time() > end:
            raise Failure(f"display rotation {when} is {state[0] * 90}°, want {want * 90}°; {state[1]}")
        time.sleep(1)


def stays_rotation(want, when, seconds):
    end = time.time() + seconds
    while time.time() < end:
        if (state := rotation())[0] != want:
            raise Failure(f"display rotation {when} turned to {state[0] * 90}°, want it to stay {want * 90}°; {state[1]}")
        time.sleep(1)


def lock_orientation_stored():
    # No file yet: no setting was ever changed.
    prefs = sh(f"run-as {PKG} sh -c 'test ! -e shared_prefs/settings.xml || cat shared_prefs/settings.xml'")
    return 'name="lockOrientation" value="true"' in prefs


def set_lock_orientation(on):
    """Toggle the lock from the deck list and wait until the new value is stored."""
    tap(scroll_to(r"Settings$"))
    wait_for(r"^Cards$")
    tap(scroll_to(r"^Cards$"))
    tap(scroll_to(r"^Lock orientation$"))
    end = time.time() + 10
    while lock_orientation_stored() != on:
        if time.time() > end:
            raise Failure(f'"Lock orientation" is not stored as {on} after the tap')
        time.sleep(1)


class SystemRotation:
    """Changes the system's rotation settings and what the emulator's accelerometer measures for one step, and puts
    everything back afterwards, also when the step fails: the later steps tap at fixed places of an upright display."""

    KEYS = ("accelerometer_rotation", "user_rotation")
    UPRIGHT, ON_ITS_SIDE = "0:9.81:0", "9.81:0:0"

    def __enter__(self):
        self.settings = {key: sh(f"settings get system {key}").strip() for key in self.KEYS}
        self.rotation = rotation()[0]
        self.fixed_mode = None
        self.acceleration = None
        return self

    def allow_user_rotation(self):
        # Android 15+ can honour user_rotation even without a rotation sensor (Wear OS 7 image). Unlike
        # "enabled", this mode still lets an app request its own orientation, which is what we want to test.
        mode = sh("wm fixed-to-user-rotation").strip()
        if mode not in ("default", "disabled", "enabled", "enabled_if_no_auto_rotation"):
            raise Failure(f"unexpected fixed-to-user-rotation mode: {mode!r}")
        if mode in ("default", "disabled"):
            self.fixed_mode = mode
            self.set_fixed_mode("enabled_if_no_auto_rotation")

    def set_fixed_mode(self, mode):
        sh(f"wm fixed-to-user-rotation {mode}")
        if sh("wm fixed-to-user-rotation").strip() != mode:
            raise Failure(f"could not set fixed-to-user-rotation to {mode}")

    def fixed_mode_back(self):
        if self.fixed_mode is not None:
            self.set_fixed_mode(self.fixed_mode)

    def set(self, auto_rotate, user_rotation):
        sh(f"settings put system accelerometer_rotation {int(auto_rotate)}; settings put system user_rotation {user_rotation}")

    def tilt(self, acceleration):
        """Turns the emulated device: x:y:z in m/s², as its accelerometer measures it."""
        if self.acceleration is None:
            self.acceleration = self.measured()
            if not self.acceleration:
                raise Failure("the emulator's accelerometer cannot be read, so it is left as it is")
        adb("emu", "sensor", "set", "acceleration", acceleration)

    def measured(self):
        m = re.search(r"acceleration\s*=\s*(\S+)", adb("emu", "sensor", "get", "acceleration"))
        return m.group(1) if m else None

    def __exit__(self, kind, *rest):
        # Each part on its own: one that fails must not keep the others from being put back.
        problems = []
        for put_back in (self.lock_off, *(lambda k=key: self.setting_back(k) for key in self.KEYS), self.fixed_mode_back,
                         self.rotation_back, self.acceleration_back):
            try:
                put_back()
            except Exception as e:  # noqa: BLE001 - collected, the other parts still run
                problems.append(str(e))
        if problems:
            message = "not everything was put back after the step: " + "; ".join(problems)
            if kind is None:
                raise Failure(message)
            print(f"     {message}", flush=True)  # the step's own failure is the one that gets reported

    def acceleration_back(self):
        if self.acceleration is not None:
            adb("emu", "sensor", "set", "acceleration", self.acceleration)

    def lock_off(self):
        # As the later steps expect it; in the file, which the stopped app reads anew.
        sh(f"am force-stop {PKG}")
        if lock_orientation_stored():
            sh(f"run-as {PKG} sed -i 's/name=\"lockOrientation\" value=\"true\"/name=\"lockOrientation\" value=\"false\"/'"
               " shared_prefs/settings.xml")
        if lock_orientation_stored():
            raise Failure("\"Lock orientation\" is still on")

    def setting_back(self, key):
        value = self.settings[key]
        sh(f"settings delete system {key}" if value == "null" else f"settings put system {key} {value}")

    def rotation_back(self):
        # Upright first: what the accelerometer measured before the step need not be a position that turns the
        # display back (a device lying flat keeps the rotation it has).
        if self.acceleration is not None:
            adb("emu", "sensor", "set", "acceleration", self.UPRIGHT)
        end = time.time() + 30
        while (state := rotation())[0] != self.rotation:
            if time.time() > end:
                raise Failure(f"display rotation is {state[0] * 90}°, was {self.rotation * 90}° before the step; {state[1]};"
                              f" accelerometer {self.measured()}, before the step {self.acceleration}")
            time.sleep(1)


marks = 0


def mark():
    """Writes a unique line into the log and returns it: only what is logged after it counts."""
    global marks
    marks += 1
    line = f"ci-mark-{marks}-"
    sh(f"log -t AnkiCi {line}")
    return line


def activity_log(marker, want, when, timeout=15):
    """Waits until what the activity has logged since `marker` (debug builds log create, resume and stop) is `want`."""
    end = time.time() + timeout
    while True:
        out = sh("logcat -d -s AnkiCi:I AnkiResume:D")
        if marker not in out:
            raise Failure(f"log marker {marker} is missing, so the log cannot be trusted")
        events = re.findall(r"AnkiResume\s*: (create|resume|stop)\b", out[out.rfind(marker):])
        if events == want:
            return
        if time.time() > end:
            raise Failure(f"{when} the activity logged {events}, expected {want}")
        time.sleep(0.5)


def start_setup(relays, pages=None):
    """Starts the app signed out, with these relays (and setup pages) instead of the built-in ones (debug builds only)."""
    sh(f"am force-stop {PKG}")
    adb("shell", "cat > /data/local/tmp/flow-signed-out.xml; chmod 644 /data/local/tmp/flow-signed-out.xml",
        input_text="<?xml version='1.0' encoding='utf-8' standalone='yes' ?>"
                   "<map><boolean name=\"signedOut\" value=\"true\" /></map>")
    sh(f"run-as {PKG} sh -c 'cp /data/local/tmp/flow-signed-out.xml shared_prefs/sync_auth.xml'")
    sh("logcat -c")
    sh(f"am start -W -n {PKG}/.MainActivity --es relays '{relays}'" + (f" --es setupPage '{pages}'" if pages else "") + " >/dev/null")
    wait_for(r"^Set up on phone$")


def with_relay(fn):
    """A step that needs the local relay; afterwards the app uses the built-in account again."""
    def run():
        if not RELAY:
            raise Failure("no relay given (last argument)")
        try:
            fn()
        finally:
            sh(f"am force-stop {PKG}; run-as {PKG} rm -f shared_prefs/sync_auth.xml")
    return run


def on_watch(url):
    """An address of this machine as the emulator reaches it."""
    return f"http://10.0.2.2:{urllib.parse.urlsplit(url).port}"


def setup_code(rid="b", other_than=None, page=PAGE):
    """Waits for the code and returns (its text, session id, key). The text comes from a file only debug builds write.
    [page] None: any address of the watch itself."""
    wait_for(r"^QR code for setting up on the phone$", timeout=40, desc=True)
    wait_for(r"On the same Wi-Fi$" if page is None else r"^Waiting for your phone")
    address = r"http://[0-9.]+:[0-9]+" if page is None else re.escape(page)
    end = time.time() + 15
    while True:
        text = adb("exec-out", f"run-as {PKG} sh -c 'cat files/setup-code.txt 2>/dev/null; true'")
        code = re.fullmatch(rf"{address}/#r={rid}&id=([A-Za-z0-9_-]{{22}})&key=([A-Za-z0-9_-]{{43}})", text)
        if code and text != other_than:
            return text, code.group(1), code.group(2)
        if time.time() > end:
            # Without the text itself: it is a secret in real use, and nothing here should get used to printing it.
            raise Failure(f"the code ({len(text)} characters) is not a new setup address with r={rid}")
        time.sleep(0.5)


class WatchPort:
    """The port of the watch behind a Wi-Fi code, on this machine. The emulator's Wi-Fi cannot be reached from outside
    and the watch listens on nothing else, so every connection goes through nc on the watch."""

    def __init__(self, url):
        self.to = urllib.parse.urlsplit(url)
        self.listener = socket.create_server(("127.0.0.1", 0))
        self.address = f"http://127.0.0.1:{self.listener.getsockname()[1]}"
        threading.Thread(target=self.accept, daemon=True).start()

    def accept(self):
        while True:
            try:
                client = self.listener.accept()[0]
            except OSError:
                return  # closed
            threading.Thread(target=self.carry, args=(client,), daemon=True).start()

    def carry(self, client):
        # nc's input stays open until the whole answer is there: on Android 11 nc ends together with its input.
        with client, subprocess.Popen(["adb", "-s", SERIAL, "shell", "-T", f"nc {self.to.hostname} {self.to.port}"],
                                      stdin=subprocess.PIPE, stdout=subprocess.PIPE, bufsize=0) as nc:
            def ask():
                try:
                    while data := client.recv(65536):
                        nc.stdin.write(data)
                except OSError:
                    pass  # one of the two has hung up

            threading.Thread(target=ask, daemon=True).start()
            try:
                answer = b""
                while data := nc.stdout.read(65536):
                    client.sendall(data)
                    answer += data
                    head, _, body = answer.partition(b"\r\n\r\n")
                    length = re.search(rb"(?i)\r\ncontent-length: *(\d+)", head)
                    if length and len(body) >= int(length[1]):
                        break
            except OSError:
                pass
            nc.kill()

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.listener.close()


def phone(url, user, password, relay=None):
    """Starts the phone's side (ci/setup_send.mjs) for a code; phone_result waits for it. Input only on stdin."""
    tool = os.path.join(os.path.dirname(os.path.abspath(__file__)), "setup_send.mjs")
    process = subprocess.Popen(["node", tool], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
    process.stdin.write(json.dumps({"url": url, "relay": relay or RELAY, "endpoint": on_watch(ENDPOINT) + "/",
                                    "user": user, "password": password}))
    process.stdin.close()
    return process


def phone_result(process, want):
    with process:
        got = json.loads(process.stdout.read())["result"]
    if got != want:
        raise Failure(f"the phone's side ended with {got!r}, want {want!r}")


def relay_state(sid):
    request = urllib.request.Request(f"{RELAY}/v1/sessions/{sid}", headers={"Origin": PAGE})
    with urllib.request.urlopen(request, timeout=10) as answer:
        return json.load(answer)["state"]


def await_confirmation(user):
    """The question before signing in, with everything that will be used."""
    wait_for(r"^Sign in\?$")
    shown = [n[0] for n in ui()]
    for text in (user, on_watch(ENDPOINT) + "/", "Not encrypted"):
        if text not in shown:
            raise Failure(f"the confirmation does not show {text!r}; visible: {[t for t in shown if t]}")


def answer(label):
    tap(scroll_to(label, desc=True, band=(0.1, 0.95)))


def no_account():
    if 'name="endpoint"' in app_prefs("sync_auth"):
        raise Failure("an account is stored")


def not_logged(*texts):
    log = app_log()
    if any(t in log for t in texts):
        raise Failure("the app's log contains the code or the account")


def scan_screen():
    """The text of the QR code on a screenshot. The one check that needs the pixels: that the code can be scanned."""
    png = adb("exec-out", "screencap", "-p", binary=True)
    return [code.text for code in zxingcpp.read_barcodes(Image.open(io.BytesIO(png)).convert("RGB"))]


def throwaway_account():
    """User name and password of no account, new each time, so that finding them in a log or file means something."""
    return f"user{secrets.token_hex(6)}", f"pass{secrets.token_hex(6)}"


def phone_setup_declined():
    user, password = throwaway_account()
    start_setup(f"b={on_watch(RELAY)}")
    wait_for(r"^Sign in on watch$")
    tap(wait_for(r"^Set up on phone$"))
    url, sid, key = setup_code()
    if scan_screen() != [url]:
        raise Failure("the code on the screen cannot be scanned, or has another content than expected")
    phone_result(phone(url, user, password), "delivered")
    await_confirmation(user)
    not_logged(sid, key, user, password)
    answer(r"^Don.t sign in$")
    wait_for(r"^Set up on phone$")
    # The code is used up: sending again changes nothing.
    phone_result(phone(url, user, password), "used")
    absent(r"^Sign in\?$")
    no_account()


def phone_setup_wrong_key():
    user, password = throwaway_account()
    start_setup(f"b={on_watch(RELAY)}")
    tap(wait_for(r"^Set up on phone$"))
    url, sid, key = setup_code()
    flipped = url[:-len(key)] + ("B" if key[0] == "A" else "A") + key[1:]
    phone_result(phone(flipped, user, password), "delivered")
    wait_for(r"^That did not work$")
    tap(wait_for(r"^New code$"))
    _, new_sid, new_key = setup_code(other_than=url)
    if new_sid == sid or new_key == key:
        raise Failure("the new code reuses the session id or the key")
    no_account()


def phone_setup_signs_in(relays=None):
    start_setup(relays or f"b={on_watch(RELAY)}")
    tap(wait_for(r"^Set up on phone$"))
    url, sid, key = setup_code()
    phone_result(phone(url, USER, PASSWORD), "delivered")
    await_confirmation(USER)
    answer(r"^Sign in$")
    wait_for(r"Geography", timeout=120)
    if not sync_outcome():
        raise Failure(f"the sync after signing in failed; visible: {[n[0] for n in ui() if n[0]]}")
    stored = dict(re.findall(r'<string name="([^"]*)">([^<]*)<', app_prefs("sync_auth")))
    if (stored.get("user"), stored.get("endpoint")) != (USER, on_watch(ENDPOINT) + "/"):
        raise Failure(f"the stored account has the entries {sorted(stored)} but not the user and server that were sent")
    if [name for name, value in stored.items() if value == PASSWORD and name != "user"] or "password" in stored:
        raise Failure("the password is stored")
    not_logged(sid, key)


def sign_out_deletes():
    # Nothing of the account stays on the watch, the start screen offers signing in again, and that starts from nothing:
    # no question which version wins, although the server's collection is not the one of a new watch.
    def files(folder):
        return sh(f"run-as {PKG} sh -c 'ls {folder} 2>/dev/null; true'").split()

    phone_setup_signs_in()
    end = time.time() + 60
    while not files("files/collection.media"):
        if time.time() > end:
            raise Failure("no media arrived; the step proves nothing")
        time.sleep(1)
    try:
        set_settings('<set name="hiddenDecks"><string>1</string></set><string name="fontSize">LARGE</string>')
        open_settings(r"^Sync")
        tap(scroll_to(r"^Server & account"))
        tap(scroll_to(r"^Sign out$"))
        wait_for(r"^Set up on phone$")
        wait_for(r"^Sign in on watch$")
        no_account()
        settings = app_prefs("settings")
        if "<string>1</string>" in settings:
            raise Failure("the hidden decks are still stored")
        if ">LARGE<" not in settings:
            raise Failure("the font size is gone, but settings stay")
        if left := files("files/collection.media"):
            raise Failure(f"{len(left)} media files are left")
        if "signing-out" in files("files"):
            raise Failure("signing out did not finish")
        db = device_db()
        left = [db.execute(f"select count(*) from {table}").fetchone()[0] for table in ("cards", "notes", "revlog")]
        db.close()
        if any(left):
            raise Failure(f"cards, notes and reviews left: {left}")
    finally:
        set_settings()
    phone_setup_signs_in()


def phone_setup_in_background():
    # The message arrives while the app is not in front: the relay keeps it until the watch is back.
    user, password = throwaway_account()
    start_setup(f"b={on_watch(RELAY)}")
    tap(wait_for(r"^Set up on phone$"))
    url, sid, _ = setup_code()
    marker = mark()
    sh("input keyevent HOME")
    activity_log(marker, ["stop"], "after the home key")
    sending = phone(url, user, password)
    end = time.time() + 20
    while (state := relay_state(sid)) != "submitted":
        if time.time() > end:
            raise Failure(f"the relay has the session as {state!r} with the app in the background, want 'submitted'")
        time.sleep(2.5)  # the relay answers 30 status requests a minute, and the phone's side asks too
    sh(f"am start -W -n {PKG}/.MainActivity >/dev/null")
    await_confirmation(user)
    phone_result(sending, "delivered")
    no_account()


def phone_setup_process_restart():
    # The secrets are only in memory: with the process gone, the code on a photo of the screen is worth nothing.
    start_setup(f"b={on_watch(RELAY)}")
    tap(wait_for(r"^Set up on phone$"))
    url, _, _ = setup_code()
    start()
    wait_for(r"^Set up on phone$")
    phone_result(phone(url, USER, PASSWORD), "undelivered")
    wait_for(r"^Set up on phone$")
    no_account()
    # The system ends the process in the background and restores the screens afterwards: without the setup that was in
    # memory this has to end on the start screen, not on a dead code or confirmation.
    start_setup(f"b={on_watch(RELAY)}")
    tap(wait_for(r"^Set up on phone$"))
    setup_code()
    old = sh(f"pidof {PKG}").split()
    if len(old) != 1:
        raise Failure(f"want one process of the app, pidof says {old!r}")
    sh("input keyevent HOME")
    end = time.time() + 30
    while sh(f"pidof {PKG}; true").split():
        if time.time() > end:
            raise Failure("am kill did not end the app in the background")
        sh(f"am kill {PKG}")  # does nothing until the system counts the app as a background process
        time.sleep(1)
    sh(f"am start -W -n {PKG}/.MainActivity >/dev/null")
    wait_for(r"^Set up on phone$")
    new = sh(f"pidof {PKG}").split()
    if len(new) != 1 or new == old:
        raise Failure(f"want one new process of the app, pidof says {new!r}, before {old!r}")
    absent(r"^QR code for setting up on the phone$", desc=True)
    absent(r"^(Sign in\?|Connecting.*)$")
    no_account()


def phone_setup_wrong_password():
    user, password = throwaway_account()
    start_setup(f"b={on_watch(RELAY)}")
    tap(wait_for(r"^Set up on phone$"))
    url, sid, key = setup_code()
    phone_result(phone(url, user, password), "delivered")
    await_confirmation(user)
    answer(r"^Sign in$")
    wait_for(r"^Wrong user name or password\.$", timeout=90)
    shown = " ".join(" ".join(n[:2]) for n in ui())
    if user in shown or password in shown:
        raise Failure("the error page shows the user name or the password")
    not_logged(sid, key, user, password)
    if user in (prefs := app_prefs()) or password in prefs:
        raise Failure("the refused account is in the stored preferences")
    no_account()


def phone_setup_without_relay():
    # Nothing answers at all: no connection. Something answers, but is no relay (the sync server): not available.
    start_setup("a=http://10.0.2.2:1")
    tap(wait_for(r"^Set up on phone$"))
    wait_for(r"^No connection$", timeout=40)
    start_setup(f"a=http://10.0.2.2:1,b={on_watch(ENDPOINT)}")
    tap(wait_for(r"^Set up on phone$"))
    wait_for(r"^Not available right now\.$", timeout=40)
    tap(scroll_to(r"^Sign in on watch$", band=(0.1, 0.95), middle=0.35))
    type_into("Server URL (empty = AnkiWeb)", on_watch(ENDPOINT) + "/")
    type_into("User", USER)
    type_into("Password", PASSWORD, masked=True)
    tap(scroll_to(r"^Sign in$"))
    end = time.time() + 90
    while 'name="endpoint"' not in app_prefs("sync_auth"):
        if time.time() > end:
            raise Failure(f"signing in on the watch did not work; visible: {[n[0] for n in ui() if n[0]]}")
        time.sleep(1)


def phone_setup_fallback_relay():
    # The first relay is down: the code names the second one (setup_code checks r=b), and signing in works.
    phone_setup_signs_in(f"a=http://10.0.2.2:1,b={on_watch(RELAY)}")


def phone_setup_fallback_page():
    # The first setup page is down, the second one shows something else, the third one is the page: the code leads there.
    class Page(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            asked.append(self.path)
            self.send_response(200)
            self.end_headers()
            self.wfile.write(self.server.answer)

        def log_message(self, *args):
            pass

    asked, servers = [], []
    try:
        for content in (b"<html>", b"0123456789" * 4 + b"\n"):
            server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Page)
            server.answer = content
            servers.append(server)
            threading.Thread(target=server.serve_forever, daemon=True).start()
        wrong, right = (f"http://10.0.2.2:{s.server_address[1]}" for s in servers)
        start_setup(f"b={on_watch(RELAY)}", f"http://10.0.2.2:1,{wrong},{right}")
        tap(wait_for(r"^Set up on phone$"))
        setup_code(page=right)
        if asked != ["/version.txt"] * 2:
            raise Failure(f"the pages were asked for {asked}")
    finally:
        for server in servers:
            server.shutdown()
            server.server_close()


def join_wifi():
    # The emulator reaches the servers of this test without Wi-Fi too, but this way needs one. Wear OS 5 lets only root
    # join it.
    join = "cmd wifi connect-network AndroidWifi open"
    for _ in range(5):
        sh(f"svc wifi enable; ({join} || su 0 {join}) >/dev/null 2>&1; true")
        for _ in range(8):
            if re.search(r"\binet ", sh("ip -4 addr show wlan0 2>/dev/null; true")):
                return
            time.sleep(1)
    raise Failure("the emulator does not join its Wi-Fi: " + sh("cmd wifi status; true").strip()[:300])

def phone_setup_on_wifi():
    # The other way is offered below the code: the watch serves the page and takes the message itself, no relay is
    # involved. And back again.
    def switch(label, **code):
        tap(scroll_to(label, band=(0.1, 0.9)))
        return setup_code(**code)

    join_wifi()
    start_setup(f"b={on_watch(RELAY)}")
    tap(wait_for(r"^Set up on phone$"))
    first, old_sid, _ = setup_code()
    switch(r"^On the same Wi-Fi$", rid="w", page=None)
    if relay_state(old_sid) != "cancelled":
        raise Failure("the code of the way over the internet still works")
    switch(r"^Over the internet$", other_than=first)
    url, sid, key = switch(r"^On the same Wi-Fi$", rid="w", page=None)
    with WatchPort(url) as watch:
        here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        files = {name: f"{folder}/{name}" for folder in ("public", "watch") for name in os.listdir(f"{here}/setup-page/{folder}")}
        for name in ("_headers", "version.txt"):  # Only the page on the internet needs these.
            files.pop(name, None)
        for path, file in {"/": "public/index.html", **{f"/{name}": file for name, file in files.items()}}.items():
            with urllib.request.urlopen(watch.address + path, timeout=30) as got, open(f"{here}/setup-page/{file}", "rb") as want:
                if got.read() != want.read():
                    raise Failure(f"the watch serves something else as {path}")
        phone_result(phone(url, USER, PASSWORD, watch.address), "delivered")
        await_confirmation(USER)
        answer(r"^Sign in$")
        wait_for(r"Geography", timeout=120)
    if 'name="endpoint"' not in app_prefs("sync_auth"):
        raise Failure("no account is stored")
    not_logged(sid, key)


def orientation_user_rotation():
    # Wear OS stores "crown on the left" as a user rotation of 180° with auto-rotate off. The app has to stand the
    # same way as the system then, with "Lock orientation" too (it used to pin the natural rotation: upside down).
    state = rotation()[1]
    needs_mode = "mSupportAutoRotation=false" in state and "mFixedToUserRotation=true" not in state
    if needs_mode and SDK < 35:
        raise Skip("this image ignores user rotation and predates enabled_if_no_auto_rotation")
    with SystemRotation() as system:
        if needs_mode:
            system.allow_user_rotation()
        system.set(auto_rotate=False, user_rotation=2)
        start()
        wait_for(r"Geography")
        expect_rotation(2, "with the system turned by 180°")
        set_lock_orientation(on=True)
        expect_rotation(2, "right after switching the lock on")
        stays_rotation(2, "with the lock on", 3)
        start()
        wait_for(r"Geography")
        expect_rotation(2, "after a restart with the lock on")
        stays_rotation(2, "after a restart with the lock on", 3)
        set_lock_orientation(on=False)
        stays_rotation(2, "after switching the lock off", 3)


def orientation_auto_rotate():
    # With auto-rotate on, the app turns with the device; "Lock orientation" keeps it the way it stands at that
    # moment, which need not be upright.
    state = rotation()[1]
    if "mSupportAutoRotation=false" in state or "mFixedToUserRotation=true" in state:
        raise Skip("the display does not follow the sensor: " + state)
    with SystemRotation() as system:
        upright, on_its_side = system.UPRIGHT, system.ON_ITS_SIDE
        system.set(auto_rotate=True, user_rotation=0)
        system.tilt(upright)
        if SDK == 30:
            # Wear OS 3 can take this first tilt for a wrist moving away (GESTURE UNGAZE) and put the
            # watch to sleep. Let the switch to the charging screen finish before waking it for the test.
            time.sleep(2)
            sh("input keyevent WAKEUP")
        start()
        wait_for(r"Geography")
        expect_rotation(0, "upright with auto-rotate on")
        # How long the turn takes tells how long to watch below that none happens.
        t = time.time()
        system.tilt(on_its_side)
        while (state := rotation())[0] == 0:
            if time.time() > t + 30:
                raise Failure(f"the app does not turn with the device although auto-rotate is on; {state[1]}")
            time.sleep(1)
        turned = state[0]
        watch = max(6, 2 * (time.time() - t))
        if SDK == 30:
            # Android 11 ignores the orientation apps request on a display that is close to square, as every
            # display here is (DisplayContent.mIgnoreRotationForApps): no app can stop the turning there.
            system.tilt(upright)
            expect_rotation(0, "upright again", timeout=30)
            print("     lock not checked: Android 11 ignores what apps request on a square display", flush=True)
            return

        def holds(when):
            """With the device upright: the display keeps its rotation when the device is put on its side."""
            time.sleep(2)
            now = rotation()
            if now[0] == turned:
                raise Failure(f"display is turned by {turned * 90}° {when} although the device is upright; {now[1]}")
            system.tilt(on_its_side)
            stays_rotation(now[0], f"{when}, with the device put on its side", watch)

        # Switched on while turned: the lock keeps this rotation. (Pinning the natural one would turn back at once.)
        set_lock_orientation(on=True)
        system.tilt(upright)
        stays_rotation(turned, "with the lock switched on while on its side and the device upright again", watch)
        # Auto-rotate switched off with the app open: nothing turns by itself now, the app follows the user's rotation.
        system.set(auto_rotate=False, user_rotation=2)
        expect_rotation(2, "after auto-rotate was switched off with the app open")
        # Switched on again while the app is in the background, where Android tells it of the change only seconds
        # later: back in front, the lock is in force at once. The activity's log shows that it really was stopped
        # by then and that the same activity came back, not a new one.
        marker = mark()
        sh("input keyevent HOME")
        activity_log(marker, ["stop"], "after the home key")
        system.set(auto_rotate=True, user_rotation=2)
        sh(f"am start -W -n {PKG}/.MainActivity >/dev/null")
        activity_log(marker, ["stop", "resume"], "back in the app")
        holds("back in the app after auto-rotate was switched on")
        # And it is in force after a new start. The new start takes the rotation the sensor gives at that moment, and
        # with the lock on nothing shows when the sensor has followed the device: wait as long as a turn is watched for.
        system.tilt(upright)
        time.sleep(watch)
        start()
        wait_for(r"Geography")
        holds("after a restart with the lock on")
        # Still on its side: switching the lock off must let the very same tilt turn the display again.
        # This also rules out a stuck sensor making the preceding hold check pass.
        set_lock_orientation(on=False)
        expect_rotation(turned, "after switching the lock off in the running app", timeout=30)


SDK = int(sh("getprop ro.build.version.sdk").strip())
sh("cmd wifi set-wifi-enabled enabled >/dev/null 2>&1; cmd wifi connect-network AndroidWifi open >/dev/null 2>&1; true")
# Keep the screen on: on the charger a watch goes to its charging screen, which lies over the app and takes the taps.
sh("svc power stayon true; input keyevent WAKEUP")
# Gboard may ask for the contacts the first time it opens, and its dialog would cover the form being filled in.
sh("pm grant com.google.android.inputmethod.latin android.permission.READ_CONTACTS >/dev/null 2>&1; true")
print("Android", sh("getprop ro.build.version.release").strip(), "| server", ENDPOINT, flush=True)
step("upload demo collection to the server", upload_demo)
step("first start downloads the collection", first_sync)
part = "sync"
step("main activity has no native title bar", native_title_bar_hidden)
step("content stays clear of the system bars", clear_of_system_bars)
step("cloze shows a gap, then the answer", cloze)
step("inline lists are stacked", lists)
step("image arrives via media sync and is shown", image)
step("rating lands in the collection and on the server", rate_and_sync)
step("undo removes the rating", undo)
step("rating toast ends when the next answer is shown", toast_ends_on_next_answer)
step("conflict asks which version wins", conflict)
# After the conflict: these ratings may reach the server, which the conflict step counts.
# The undo steps first: they bring the card back for the next one.
step("undo of the last card works on the finished screen", done_undo)
step("undo of suspending the last card works on the finished screen", done_undo_suspend)
step("back to decks is reachable after the last card", done_back_reachable)
step("background sync brings changes from elsewhere", background_sync)
step("eye button shows and hides the password", password_eye)
step("a failed sign-in shows and logs only its error class", failed_sign_in)
step("a server cannot move the sync to another address", endpoint_switch_refused)
part = "ui"
step("phone setup: declining keeps the watch signed out", with_relay(phone_setup_declined))
step("phone setup: a wrong key is refused, a new code is really new", with_relay(phone_setup_wrong_key))
step("phone setup: signs in and syncs, leaves no secrets behind", with_relay(phone_setup_signs_in))
step("signing out deletes everything and leads to the start screen", with_relay(sign_out_deletes))
step("phone setup: a message sent with the app in the background arrives", with_relay(phone_setup_in_background))
step("phone setup: a restarted process forgets the code", with_relay(phone_setup_process_restart))
step("phone setup: a wrong password shows and logs only its error class", with_relay(phone_setup_wrong_password))
step("phone setup: without a relay the watch says so, signing in on it works", with_relay(phone_setup_without_relay))
step("phone setup: the second relay steps in for the first", with_relay(phone_setup_fallback_relay))
step("phone setup: the code leads to a setup page that answers", with_relay(phone_setup_fallback_page))
step("phone setup: on the same Wi-Fi the watch takes the message itself", with_relay(phone_setup_on_wifi))
step("first tip appears on a fresh start and not again once closed", tips_first_once)
step("a tap on a tip only closes it, nothing below is touched", tip_tap_stays_on_tip)
step("after three ratings the app asks once what the buttons should show", labels_question)
step("\"Show tips again\" brings the tips back", tips_shown_again)
step("no swipe tip when both swipes are off", no_swipe_tip_without_swipes)
step("swiping on the swipe tip grades exactly once", swipe_on_swipe_tip_grades_once)
step("only the chosen rating buttons, in the chosen order", chosen_buttons)
step("rating buttons do not overlap for screen readers", rating_nodes_apart)
step("round rating buttons do not overlap for screen readers", round_nodes_apart)
step("round rating buttons grade, also in the room around them", round_buttons_rate)
step("an image right above the thin rating bar opens and grades nothing", image_above_thin_bar)
step("without buttons the answer comes without them", no_buttons)
step("rating buttons and their height are changed in the settings", rating_bar_settings)
step("the style and the values of the round buttons are changed in the settings", round_button_settings)
step("a long press opens the card menu and does nothing else", card_menu_only_opens)
step("flag and mark are saved, the card stays where it is", flag_and_mark)
# Before the steps that take cards out of the French deck: it needs a next card after the rating.
step("undo is in the card menu once the pill is gone", undo_from_menu)
step("undo goes when a flag or mark was set after the rating", undo_only_what_it_names)
step("bury and suspend take the card out, undo brings it back", bury_and_suspend)
step("the assistant sets up the buttons step by step", button_wizard)
step("the presets in the settings change labels, height and fade together", presets)
step("a tap on the ringed deck closes the tip and opens the deck", tip_ring_tap_opens_deck)
step("back on a tip closes it; only the back tip goes back", back_on_tips)
step("opened from the app list and the watch face, back leaves the app at once", back_after_second_start)
step("\"Skip all tips\" hides every tip, also after a restart", skip_all_tips)
step("\"Got it\" on the watch face tip closes it", complication_tip_button)
# Last: they turn the display.
step("app stands like the system at 180°, also with the orientation lock", orientation_user_rotation)
step("auto-rotate turns the app, the orientation lock stops it", orientation_auto_rotate)
shutil.rmtree(TMP, ignore_errors=True)
print(f"SUMMARY {passed} passed, {failed} failed, {skipped} skipped")
sys.exit(1 if failed else 0)
