"""Builds a neutral demo collection (no real cards) for screenshots and the emulator end-to-end tests.
Usage: python -I make_demo_collection.py <output collection.anki2>"""
import os, struct, sys, zlib
from anki.collection import Collection

path = sys.argv[1]
if os.path.exists(path):
    os.remove(path)
col = Collection(path)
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
# Code block with aligned columns and a small font size from the editor, inline code with a dark background.
code_css = """.card { font-family: arial; font-size: 20px; color: black; background-color: white; }
code { background-color: #333; color: #eee; font-size: 0.95em; }"""
code = styled_model("Code template", code_css, "{{Front}}", "{{FrontSide}}\n<hr id=answer>\n{{Back}}")
add(code, deck("Stress::Code"), [
    '<pre style="font-size:14px">main.cpp    #include "display.h"\n'
    'display.cpp #include "display.h"\n'
    'display.h   #include "gpio.h"\n'
    'gpio.cpp    #include "gpio.h"</pre>'
    'Which files are recompiled when <code>gpio.h</code> changes?',
    'All three <code>.cpp</code> files:<ul>'
    '<li><code>gpio.cpp</code> includes it directly</li>'
    '<li><code>display.cpp</code> and <code>main.cpp</code> through <code>display.h</code></li></ul>',
])


def png(width, height, pixel):
    """Minimal RGB PNG without extra dependencies; pixel(x, y) returns an (r, g, b) tuple."""
    raw = b"".join(b"\0" + b"".join(bytes(pixel(x, y)) for x in range(width)) for y in range(height))
    chunk = lambda kind, data: struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))

# One card with an image, synced as media (used by the end-to-end test).
flag = col.media.write_data("flag-japan.png", png(120, 80, lambda x, y: (188, 0, 45) if (x - 60) ** 2 + (y - 40) ** 2 < 24 ** 2 else (255, 255, 255)))
add(basic, deck("Geography::Flags"), [f'Which country? <img src="{flag}">', "Japan"])

# Make a few cards due already so the numbers look mixed.
for cid in list(col.find_cards("deck:Languages::Spanish"))[:3] + list(col.find_cards("deck:Geography::Capitals"))[:4]:
    card = col.get_card(cid)
    col.sched.set_due_date([cid], "0")
col.close()
print("ok")
