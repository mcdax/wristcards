"""Builds a neutral demo collection (no real cards) for screenshots and the emulator end-to-end tests.

Usage: python -I make_demo_collection.py <output collection.anki2>          (needs the anki package)
       python -I make_demo_collection.py --fingerprint <collection.anki2>   (standard library only)

Every build gives the same collection, so a "before" screenshot the warm-up took shows what a later /screens run would
take (ci/screens.py reuses it). What Anki would take from the clock is fixed: the ids of notes, cards, decks and note
types, the guids, the modification times, and the review log stays empty. The cards due for review are due on fixed
days before TODAY, one day apart, so their order does not depend on the scheduler's tie break. Only the creation time
(crt) follows the clock: it is moved back so that the day of the build is the scheduler's day TODAY. The emulator's
clock is set to the runner's (ci/emulator_clock.sh), so the app shows the same due cards and the same intervals on the
rating buttons whatever day the collection was built.

--fingerprint prints a hash of the content (every table except the creation time, and the media files). It is part of
every screenshot's key (ci/screens.py), together with day(): the scheduler's day on the emulator, which differs from
TODAY only if the day rolled over (4 am) since the build. Either difference makes no key match, so nothing is reused.
"""
import hashlib
import json
import os
import shutil
import sqlite3
import struct
import sys
import tempfile
import zlib
from datetime import datetime, timedelta, timezone

# The scheduler's day number on the day of the build (days since crt).
TODAY = 1000
# Cards due for review: the first ones of these decks, the first one the most overdue.
DUE = (("Languages::Spanish", 3), ("Geography::Capitals", 4))
# Instead of the clock: ids (ms) start here, modification times (s) are this.
ID_BASE = 1_700_000_000_000
MTIME = 1_700_000_000


def fill(col):
    """The decks, notes and media of the demo collection."""
    basic = col.models.by_name("Basic") or col.models.by_name("Einfach")
    cloze = col.models.by_name("Cloze") or col.models.by_name("Lückentext")

    def deck(name):
        return col.decks.id(name)

    def add(model, did, fields, tags=()):
        n = col.new_note(model)
        for i, v in enumerate(fields):
            n.fields[i] = v
        n.tags = list(tags)
        col.add_note(n, did)

    es = deck("Languages::Spanish")
    for q, a in [("the apple", "la manzana"), ("to learn", "aprender"), ("the library", "la biblioteca"),
                 ("tomorrow", "mañana"), ("the bridge", "el puente"), ("to remember", "recordar"),
                 ("the watch", "el reloj"), ("always", "siempre")]:
        add(basic, es, [q, f"<b>{a}</b>"])
    fr = deck("Languages::French")
    for q, a in [("the cat", "le chat"), ("good morning", "bonjour"), ("the book", "le livre")]:
        add(basic, fr, [q, f"<b>{a}</b>"])

    # Colors from inline styles in the formats Anki's editor writes: rgb(), 3-digit hex, no space after ';'.
    colors = deck("Colors")
    add(basic, colors, [
        '<div style="font-size:22px">Color <span style="color: rgb(0, 85, 255)">blue</span></div>'
        '<div style="font-size:16px;color:#666">Subtitle</div>'
        '<div style="color:#b00">Warning</div>',
        '<div style="color:#1a6">Green answer</div>'
        '<span style="background-color:#ffcc00">Highlighted</span>',
    ])

    geo = deck("Geography::Capitals")
    for c, cap in [("Portugal", "Lisbon"), ("Canada", "Ottawa"), ("Australia", "Canberra"), ("Kenya", "Nairobi"),
                   ("Japan", "Tokyo"), ("Chile", "Santiago"), ("Norway", "Oslo"), ("Vietnam", "Hanoi")]:
        add(basic, geo, [f"Capital of <b>{c}</b>?", cap])

    bio = deck("Science::Biology")
    for t in ["The {{c1::mitochondria}} is the powerhouse of the cell.",
              "Plants convert light into chemical energy through {{c1::photosynthesis}}.",
              "DNA is made of four bases: adenine, thymine, {{c1::guanine}} and cytosine.",
              "The human heart has {{c1::four}} chambers."]:
        add(cloze, bio, [t, ""])

    sci = deck("Science::Physics")
    add(basic, sci, ["Name the three laws of motion: inertia · acceleration · action and reaction.",
                     "Isaac Newton, <i>Principia</i> (1687)<hr id=extra>• An object stays at rest unless a force acts on it<br>• F = m · a<br>• Every action has an equal and opposite reaction"])
    add(basic, sci, ["Speed of light in vacuum?", "≈ 300,000 km/s"])

    # Regression cards for spacing, nested highlights and template-wide font sizes.
    def styled_model(name, css, front, back):
        m = col.models.copy(basic)
        m["name"] = name
        m["css"] = css
        m["tmpls"][0]["qfmt"] = front
        m["tmpls"][0]["afmt"] = back
        col.models.update_dict(m)
        return col.models.by_name(name)

    add(basic, deck("Stress::Nested"), [
        '<div style="color:#b00"><div>Line A</div><div>Line B</div></div><div>After</div>'
        '<div style="color:red"></div>foo <span style="color:#c00"> bar</span> baz',
        'Normal <span style="background-color: rgb(255, 255, 0);">highlighted</span> text'
        '<br><span style="background-color:#ff0"><font color="#000000">font on yellow</font></span>'
        '<br><span style="background-color: rgb(255, 255, 255); color: rgb(34, 34, 34);">pasted from a web page</span>',
    ])
    ug_css = """.card { padding: 1em 0; background-color: white; color: black; font-family: Verdana; font-size: 16px; text-align: center; }
.type { margin-bottom: 0.25em; color: #333; font-size: 70%; font-weight: bold; text-transform: uppercase; }
.info { max-width: 30em; margin: 0.75em auto; color: #333; font-size: 90%; font-style: italic; }
.value { font-size: 150%; }
.value--top { margin-top: 1em; }
.night_mode .info, .night_mode .type, .nightMode .info, .nightMode .type { color: #ccc; }
hr { margin: 1.5em 0; }"""
    ug = styled_model("Atlas template", ug_css,
        '<div dir="ltr">\n  <div class="value value--top">{{Front}}</div>\n  <div class="info">Island country in South Asia</div>\n\n  <hr>\n\n  <div class="type">Capital</div>\n  <div class="value">?</div>\n</div>',
        '<div dir="ltr">\n<div class="value value--top">{{Front}}</div>\n<div class="info">Island country in South Asia</div>\n\n<hr id=answer>\n\n<div class="type">Capital</div>\n<div class="value">{{Back}}</div>\n<div class="info">Official capital; Colombo is the largest city</div>\n</div>')
    add(ug, deck("Stress::Atlas"), ["Sri Lanka", "Sri Jayawardenepura Kotte"])
    ank_css = """html { font-size: 28px; }
.card { color: black; background-color: #D1CFCE; text-align: center; font-size: 1rem; }
.nightMode.card, .night_mode .card { color: #FFFAFA !important; }
.nightMode #extra, .night_mode #extra { color: magenta; }
.front { color: #036; }"""
    ank = styled_model("Board template", ank_css,
        '<div class="front">\n  {{Front}}\n</div>',
        '{{FrontSide}}\n<hr id=answer>\n<div id="text">\n  {{Back}}\n</div>\n<div id="extra">Pathognomonic finding: intranuclear inclusion bodies</div>')
    add(ank, deck("Stress::Board"), ["Which enzyme is deficient in classic galactosemia?", "Galactose-1-phosphate uridyltransferase"])


    def png(width, height, pixel):
        """Minimal RGB PNG without extra dependencies; pixel(x, y) returns an (r, g, b) tuple."""
        raw = b"".join(b"\0" + b"".join(bytes(pixel(x, y)) for x in range(width)) for y in range(height))
        chunk = lambda kind, data: struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
        return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
                + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))

    # One card with an image, synced as media (used by the end-to-end test).
    flag = col.media.write_data("flag-japan.png", png(120, 80, lambda x, y: (188, 0, 45) if (x - 60) ** 2 + (y - 40) ** 2 < 24 ** 2 else (255, 255, 255)))
    add(basic, deck("Geography::Flags"), [f'Which country? <img src="{flag}">', "Japan"])
    # An image on an answer (the second Physics card), where tapping it enlarges it; the zoom tip points at it.
    spectrum = col.media.write_data("spectrum.png", png(160, 80, lambda x, y: (
        int(255 * max(0, 1 - abs(x - 20) / 50)) + int(255 * max(0, 1 - abs(x - 140) / 40)) // 2,
        int(255 * max(0, 1 - abs(x - 80) / 50)),
        int(255 * max(0, 1 - abs(x - 130) / 50)))))
    light = col.get_note(col.find_notes('"front:Speed of light*"')[0])
    light.fields[1] += f'<br><img src="{spectrum}">'
    col.update_note(light)

    # Readings above the text (ruby), as {{furigana:Field}} writes them: a word whose readings are wider than the
    # characters, then a sentence that wraps, a gap with a reading, a line without any and a font size of its own.
    add(basic, deck("Stress::Ruby"), [
        "<ruby><rb>東京</rb><rt>とうきょう</rt></ruby>に<ruby><rb>行</rb><rt>い</rt></ruby>く",
        '<ruby><rb>日本語</rb><rt>にほんご</rt></ruby>を<ruby><rb>毎日</rb><rt>まいにち</rt></ruby>'
        '<span class="cloze"><ruby><rb>勉強</rb><rt>べんきょう</rt></ruby></span>しています。'
        "<br>I study Japanese every day."
        '<br><span style="font-size: 28px"><ruby>漢<rp>(</rp><rt>かん</rt><rp>)</rp>字<rp>(</rp><rt>じ</rt><rp>)</rp></ruby></span>',
    ])

    # A few cards due already, so the numbers look mixed.
    for name, count in DUE:
        cards = sorted(col.find_cards(f'"deck:{name}"'))[:count]
        col.sched.set_due_date(cards, "0")
        for i, cid in enumerate(cards):
            col.db.execute("update cards set due = ? where id = ?", TODAY - (count - 1 - i), cid)


def fix_clock_values(col):
    """Replaces the values Anki took from the clock with fixed ones (see the top)."""
    db = col.db
    # set_due_date logs a manual entry per card (type 4), with the time as its id; the tests count real reviews only.
    db.execute("delete from revlog")
    # Fields and templates of note types carry random ids (to match them on import).
    n = 0
    for entry in sorted(col.models.all_names_and_ids(), key=lambda e: e.id):
        note_type = col.models.get(entry.id)
        for item in note_type["flds"] + note_type["tmpls"]:
            n += 1
            item["id"] = ID_BASE + 500_000 + n
        col.models.update_dict(note_type)

    def renumber(table, base, refs):
        """New ids base + 1, base + 2 ... in the order of the old ones (the default deck, id 1, stays)."""
        old = db.list(f"select id from {table} where id > 1 order by id")
        new = {o: base + i for i, o in enumerate(old, 1)}
        for o, n in new.items():
            db.execute(f"update {table} set id = ? where id = ?", n, o)
            for ref_table, column in refs:
                db.execute(f"update {ref_table} set {column} = ? where {column} = ?", n, o)
        return new

    renumber("decks", ID_BASE + 100_000, [("cards", "did"), ("cards", "odid")])
    note_types = renumber("notetypes", ID_BASE + 200_000, [("notes", "mid"), ("fields", "ntid"), ("templates", "ntid")])
    renumber("notes", ID_BASE + 300_000, [("cards", "nid")])
    renumber("cards", ID_BASE + 400_000, [("revlog", "cid")])
    for i, nid in enumerate(db.list("select id from notes order by id"), 1):
        db.execute("update notes set guid = ? where id = ?", f"demo{i:04d}", nid)
    db.execute("update notes set mod = ?", MTIME)
    db.execute("update cards set mod = ?", MTIME)
    for table in ("decks", "notetypes", "templates", "deck_config", "config"):
        db.execute(f"update {table} set mtime_secs = ? where mtime_secs != 0", MTIME)
    # The last deck and note type used for adding, under keys that contain the old ids.
    db.execute("delete from config where key like '\\_deck\\_%' escape '\\' or key like '\\_nt\\_%' escape '\\'")
    current = db.scalar("select cast(val as text) from config where key = 'curModel'")
    if current and int(current) in note_types:
        db.execute("update config set val = cast(? as blob) where key = 'curModel'", str(note_types[int(current)]))
    db.execute("update col set mod = ?, scm = ?", MTIME * 1000, MTIME * 1000)


def set_today(path, col=None):
    """Moves crt so that the scheduler's day is TODAY; returns the reopened collection. Reopened, since the backend
    keeps the day it computed until the next rollover."""
    from anki.collection import Collection
    for _ in range(3):
        if col is None:
            col = Collection(path)
        shift = TODAY - col.sched.today
        if shift == 0:
            return col
        col.db.execute("update col set crt = crt - ?", shift * 86400)
        col.close()
        col = None
    raise SystemExit("could not move the collection's creation time to day %d" % TODAY)


def build(path):
    if os.path.exists(path):
        os.remove(path)
    col = set_today(path)
    fill(col)
    fix_clock_values(col)
    col.close()
    # Built across the rollover: move crt once more (the due days are relative to it).
    set_today(path).close()
    # Opening and closing the collection sets its modification time; the table col has no Anki collations.
    db = sqlite3.connect(path)
    with db:
        db.execute("update col set mod = ?", (MTIME * 1000,))
    db.close()


def fingerprint(path):
    """Hash of the collection's content: all tables except crt (only its time of day counts) and the media files."""
    with tempfile.TemporaryDirectory() as tmp:
        # A copy: opening the collection itself could leave journal files next to it.
        copy = os.path.join(tmp, "collection.anki2")
        shutil.copyfile(path, copy)
        db = sqlite3.connect(copy)
        db.create_collation("unicase", lambda a, b: (a.casefold() > b.casefold()) - (a.casefold() < b.casefold()))
        dump = []
        for (table,) in db.execute("select name from sqlite_master where type = 'table' and name not like 'sqlite%'"
                                   " order by name"):
            columns = [c[1] for c in db.execute(f"pragma table_info({table})")]
            rows = []
            for row in db.execute(f"select * from {table}"):
                row = [v.hex() if isinstance(v, bytes) else v for v in row]
                if table == "col":
                    row[columns.index("crt")] %= 86400
                rows.append(row)
            dump.append([table, columns, sorted(rows, key=json.dumps)])
        db.close()
    media = path[:-len(".anki2")] + ".media" if path.endswith(".anki2") else None
    if media and os.path.isdir(media):
        dump.append(["media", sorted([name, hashlib.sha256(open(os.path.join(media, name), "rb").read()).hexdigest()]
                                     for name in os.listdir(media))])
    return hashlib.sha256(json.dumps(dump, sort_keys=True).encode()).hexdigest()[:16]


def day(path, now, minutes_west):
    """The scheduler's day number of the collection at `now` (Unix seconds) on a device `minutes_west` of UTC,
    computed as Anki does (rslib, sched_timing_today_v2_new): local dates of crt and now, minus one before the
    rollover hour."""
    db = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
    try:
        crt = db.execute("select crt from col").fetchone()[0]
        config = {key: json.loads(bytes(val)) for key, val in db.execute(
            "select key, val from config where key in ('creationOffset', 'rollover')")}
    finally:
        db.close()
    created = datetime.fromtimestamp(crt, timezone(timedelta(minutes=-config.get("creationOffset", 0))))
    current = datetime.fromtimestamp(now, timezone(timedelta(minutes=-minutes_west)))
    days = (current.date() - created.date()).days - (0 if current.hour >= config.get("rollover", 4) else 1)
    return max(days, 0)


if __name__ == "__main__":
    if sys.argv[1] == "--fingerprint":
        print(fingerprint(sys.argv[2]))
    else:
        build(sys.argv[1])
        print("ok", fingerprint(sys.argv[1]))
