#!/usr/bin/env python3
"""End-to-end flow test: sync with a real Anki sync server, card rendering, rating, undo and a sync conflict.

Usage: flow_test.py <adb serial> <server endpoint> <user:password> <demo collection.anki2>
Needs the anki Python package (server-side checks act as a second Anki client) and a running sync server
(`python -m anki.syncserver`) that the debug build reaches with its built-in account (local.properties).
The app's own collection is read by pulling it from the device and querying it with sqlite3.
Checks use the UI tree (uiautomator dump), never screenshots: shown texts and image descriptions.
"""
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET

from anki.collection import Collection
from anki.sync_pb2 import SyncCollectionResponse

SERIAL, ENDPOINT, CREDENTIALS, DEMO = sys.argv[1:5]
USER, PASSWORD = CREDENTIALS.split(":", 1)
PKG = "de.mcdax.wristcards"
TMP = tempfile.mkdtemp(prefix="flow-")
# Real answers only; the demo collection also has manual rescheduling entries (type 4).
REVIEWS = "type between 0 and 3"
passed, failed = 0, 0


class Failure(Exception):
    pass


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


def ui():
    """Visible nodes as (text, content description, center)."""
    nodes = []
    for n in ui_tree().iter("node"):
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds", "[0,0][0,0]")))
        nodes.append((n.get("text", ""), n.get("content-desc", ""), ((x1 + x2) // 2, (y1 + y2) // 2)))
    return nodes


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


def start(deck=None):
    sh(f"am force-stop {PKG}")
    sh(f"am start -W -n {PKG}/.MainActivity" + (f" --es deck '{deck}'" if deck else "") + " >/dev/null")


def device_revlog():
    """(count, last ease) of the review log in the app's collection; the app is stopped first."""
    db = device_db()
    count, ease = db.execute(f"select count(*), (select ease from revlog where {REVIEWS} order by id desc limit 1)"
                             f" from revlog where {REVIEWS}").fetchone()
    db.close()
    return count, ease


def device_db():
    """The app's collection, pulled from the device; the app is stopped first."""
    sh(f"am force-stop {PKG}")
    local = os.path.join(TMP, "device.anki2")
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
    global passed, failed
    t = time.time()
    try:
        fn()
        print(f"OK   {name} ({time.time() - t:.0f}s)", flush=True)
        passed += 1
    except Exception as e:  # noqa: BLE001 - every failure is reported and the next step still runs
        print(f"FAIL {name}: {e}", flush=True)
        failed += 1
        try:  # screenshot of the failing state for the artifact, for humans only
            open(f"flow-fail-{passed + failed}.png", "wb").write(adb("exec-out", "screencap", "-p", binary=True))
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
    start()
    wait_for(r"Languages", timeout=120)
    wait_for(r"Synced", timeout=60)


def native_title_bar_hidden():
    wait_for(r"Languages")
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
    # The first deck: with bars the screen shows fewer decks, "Languages" may be below the fold.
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
    wait_for(r"Languages")
    # Let the app's sync finish before this test reads the server: both at once is refused by the server
    # ("Only one copy of Anki can sync"). If it still clashed with an earlier client, sync once more.
    if not sync_outcome():
        start("Spanish")
        wait_for(r".")
        sh("input keyevent BACK")
        wait_for(r"Languages")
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
    time.sleep(1.5)
    count, _ = device_revlog()
    if count != 1:
        raise Failure(f"device review log has {count} entries after undo, want 1")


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
    wait_for(r"Languages", timeout=10)


def done_undo():
    rate_last_card()
    tap(wait_for(r"^Undo$", timeout=5, desc=True))
    # The card comes back with its answer and the rating buttons, as after any undo.
    wait_for(r"^Japan$", timeout=10)
    wait_for(r"^Again")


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
    wait_for(r"Languages")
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


SDK = int(sh("getprop ro.build.version.sdk").strip())
sh("cmd wifi set-wifi-enabled enabled >/dev/null 2>&1; cmd wifi connect-network AndroidWifi open >/dev/null 2>&1; true")
print("Android", sh("getprop ro.build.version.release").strip(), "| server", ENDPOINT, flush=True)
step("upload demo collection to the server", upload_demo)
step("first start downloads the collection", first_sync)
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
# Undo first: it brings the card back for the second step.
step("undo of the last card works on the finished screen", done_undo)
step("back to decks is reachable after the last card", done_back_reachable)
step("background sync brings changes from elsewhere", background_sync)
shutil.rmtree(TMP, ignore_errors=True)
print(f"SUMMARY {passed} passed, {failed} failed")
sys.exit(1 if failed else 0)
