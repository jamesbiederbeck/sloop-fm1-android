#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Vendor the SLOOP web editor (github.com/isod89/sloop-fm1, web/editor.html, GPL-3.0-only) as web/editor.html,
with the one change this app needs: a TRANSPORT choice. The editor talks to the FM-1 through a WebMIDI-like
`access` object (inputs/outputs Maps, output.send, input.onmidimessage), so:
  - "USB device": unchanged, navigator.requestMIDIAccess({sysex: true}), the real FM-1 over USB;
  - "Built-in SLOOP": the object the host page provides as window.parent.sloopMidi (the firmware core running
    in this page's AudioWorklet).
Every replacement must match exactly once, so an upstream change that moves them fails loudly.

  python3 web/vendor/sync-editor.py PATH/TO/sloop-fm1/web/editor.html"""
import re, sys, shutil, os

src = open(sys.argv[1], encoding="utf-8").read()
here = os.path.dirname(os.path.abspath(__file__))
out = os.path.join(here, "..", "editor.html")

def sub(old, new, regex=False):
    global src
    n = len(re.findall(old, src, re.S)) if regex else src.count(old)
    if n != 1:
        sys.exit("patch does not apply (%d matches): %s" % (n, old[:70]))
    src = re.sub(old, lambda m: new, src, flags=re.S) if regex else src.replace(old, new)

# no PWA (service worker, manifest: the host page owns those) and no offline-download link
sub(r"<!--PWA-->.*?<!--/PWA-->", "", True)
sub(r"/\*PWA\*/.*?/\*/PWA\*/", "", True)
sub(r"<!--DL-->.*?<!--/DL-->", "", True)

# the transport choice, next to the Connect button
sub('<button id="connect" class="pri" data-t="connect" data-ic="port_usb_c"></button>',
    '<select id="transport" title="Transport" hidden><option value="builtin">Built-in SLOOP</option>'
    '<option value="usb">USB device (FM-1)</option></select>\n      '
    '<button id="connect" class="pri" data-t="connect" data-ic="port_usb_c"></button>')

# the access object per transport
sub("let access = null;     /* MIDIAccess */",
    """let access = null;     /* MIDIAccess */
/* SLOOP web app: the host page (window.parent.sloopMidi) offers the firmware running in the page as a WebMIDI-like
   access object. The editor then has two transports, chosen in #transport: the built-in one, or a real FM-1 over USB. */
const builtin = (() => { try { return window.parent !== window && window.parent.sloopMidi || null; } catch (e) { return null; } })();
let accessKind = null;
const transportKind = () => (builtin && $("transport").value === "builtin" ? "builtin" : "usb");
if (builtin) { $("transport").hidden = false; $("transport").value = new URLSearchParams(location.search).get("transport") === "usb" ? "usb" : "builtin"; }""")
sub('if (!MOCK && !navigator.requestMIDIAccess) { sayK("nomidi"); return; }\n  $("connect").disabled = true;',
    'if (!MOCK && transportKind() === "usb" && !navigator.requestMIDIAccess) { sayK("nomidi"); return; }\n  $("connect").disabled = true;\n  if (accessKind !== transportKind()) { access = null; accessKind = transportKind(); }')
sub("""        try { access = await navigator.requestMIDIAccess({ sysex: true }); }
        catch (e) { sayK("denied"); return; }""",
    """        if (accessKind === "builtin") access = builtin;
        else {
          try { access = await navigator.requestMIDIAccess({ sysex: true }); }
          catch (e) { sayK("denied"); return; }
        }""")
# changing transport while connected: disconnect first
sub("function disconnect(reasonKey", """if (builtin) $("transport").addEventListener("change", () => { if (dev) disconnect(); access = null; });
function disconnect(reasonKey""")
# the page-level "this browser cannot" warning only matters for USB
sub('if (!MOCK && !navigator.requestMIDIAccess) sayK("nomidi");',
    'if (!MOCK && !builtin && !navigator.requestMIDIAccess) sayK("nomidi");')

# the installer and the PWA files are not part of this app
sub('<a class="dim" href="../installer/" data-t="installer"></a>',
    '<a class="dim" href="https://github.com/isod89/sloop-fm1" target="_blank" rel="noopener" data-t="installer"></a>')
open(out, "w", encoding="utf-8").write(src)
for f in ("fukiai.ttf", "FUKIAI-LICENSE.txt"):
    shutil.copy(os.path.join(os.path.dirname(sys.argv[1]), f), os.path.join(here, "..", f))
print("wrote", os.path.normpath(out))
