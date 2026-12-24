"""Drive the native omnibox, web controls and Android windows of an idle test phone."""
import re
import shlex
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET
from pathlib import Path

from server import Fixture, options

PACKAGE = "me.hyunseob.droidpod"
ACTIVITY = PACKAGE + "/.BrowserActivity"
LABELS = {}
for path in (Path(__file__).resolve().parents[2] / "android-app/res").glob("values*/strings.xml"):
    for node in ET.parse(path).findall("string"):
        LABELS.setdefault(node.get("name"), set()).add(node.text)


def require(ok, message):
    if not ok:
        raise AssertionError(message)
    return ok


def wait(test, message, timeout=6):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        result = test()
        if result:
            return result
        time.sleep(.09)
    raise AssertionError(message)


class Phone:
    def __init__(self, serial, site):
        self.adb = ["adb", "-s", serial]
        self.site = site
        self.count = 0

    def shell(self, *args):
        command = shlex.join(map(str, args))
        out = subprocess.run(self.adb + ["shell", command], check=True, timeout=20,
                             text=True, capture_output=True)
        return out.stdout.replace("\r", "")

    def focus(self):
        line = next((s for s in self.shell("dumpsys", "window").splitlines()
                     if "mCurrentFocus=" in s), "")
        return line.replace(PACKAGE + "/" + PACKAGE + ".", PACKAGE + "/.")

    def launch(self):
        self.shell("am", "start", "-W", "-n", PACKAGE + "/.BrowserLauncherActivity")
        wait(lambda: ACTIVITY in self.focus(), "BrowserActivity did not come to the foreground")

    def tree(self):
        # Like the audit prototype, accumulate offsets down the native View hierarchy.
        raw = self.shell("dumpsys", "activity", ACTIVITY).partition("View Hierarchy")[2]
        nodes, stack = [], []
        for line in raw.splitlines():
            match = re.match(r"^(\s*)([\w.$]+)\{\w+ (\S+) \S+ (-?\d+),(-?\d+)-(-?\d+),(-?\d+)", line)
            if not match:
                if nodes and not line.strip():
                    break
                continue
            depth = len(match[1])
            while stack and stack[-1][0] >= depth:
                stack.pop()
            _, x, y, parent = stack[-1] if stack else (0, 0, 0, True)
            left, top, right, bottom = map(int, match.group(4, 5, 6, 7))
            visible = parent and match[3].startswith("V")
            stack.append((depth, x + left, y + top, visible))
            if visible and right > left and bottom > top:
                nodes.append((match[2].split(".")[-1], (left+x, top+y, right+x, bottom+y)))
        return nodes

    def bounds(self, kind):
        return next((rect for name, rect in self.tree() if name == kind), None)

    def xml(self):
        # Android 17's shell does not always have a tty. Keep dumps ephemeral.
        path = self.shell("mktemp").strip()
        try:
            self.shell("uiautomator", "dump", path)
            result = self.shell("cat", path)
        finally:
            self.shell("rm", "-f", path)
        start, end = result.find("<hierarchy"), result.rfind("</hierarchy>")
        require(start >= 0 and end >= start, "Cannot read Android window hierarchy")
        return list(ET.fromstring(result[start:end+12]).iter("node"))

    def native(self, key):
        for node in self.xml():
            for attr in ("text", "content-desc"):
                if node.get(attr) in LABELS[key]:
                    return tuple(map(int, re.findall(r"\d+", node.get("bounds"))))
        raise AssertionError("Android control missing: " + key)

    def address(self):
        return next((n.get("text") for n in self.xml() if n.get("class", "").endswith("EditText")), "")

    def tap(self, rect, x=.5, y=.5, hold=False):
        require(ACTIVITY in self.focus(), "Refusing to tap outside the test browser")
        require(rect and 0 < x < 1 and 0 < y < 1, "Control outside visible bounds")
        a, b, c, d = rect
        pt = round(a+(c-a)*x), round(b+(d-b)*y)
        if hold:
            self.shell("input", "swipe", *pt, *pt, 900)
        else:
            self.shell("input", "tap", *pt)

    def back(self):
        self.shell("input", "keyevent", "BACK")
        time.sleep(.35)

    def omni(self, target):
        self.tap(self.bounds("EditText"))
        time.sleep(.3)
        require(ACTIVITY in self.focus(), "Focus changed while editing the address")
        self.shell("input", "keycombination", "113", "29")  # Ctrl+A
        self.shell("input", "text", target)
        start = time.monotonic()
        self.shell("input", "keyevent", "ENTER")
        return start

    def event(self, start, **fields):
        def find():
            return next((e for e in reversed(self.site.since(start))
                         if all(e.get(k) == v for k, v in fields.items())), None)
        return wait(find, "Missing fixture event for " + str(fields), 9)

    def point(self, control):
        rect = self.bounds("CefriumSurfaceContainer")
        state = self.event(time.monotonic(), type="tick")
        return rect, state["box"][control]

    def web(self, control, hold=False):
        rect, xy = self.point(control)
        start = time.monotonic()
        self.tap(rect, *xy, hold=hold)
        return start

    def toolbar(self, name):
        nodes = self.tree()
        a, b, c, d = next(rect for kind, rect in nodes if kind == "EditText")
        rects = [rect for kind, rect in nodes if kind == "TextView" and rect[0] >= c
                 and rect[1] <= (b+d)/2 <= rect[3]]
        return sorted(rects)[-2 if name == "tabs" else -1]

    def passed(self, label):
        self.count += 1
        print(f"{self.count:02d} PASS  {label}", flush=True)

    def run(self, language):
        self.launch()
        initial = self.xml()
        require(not any(n.get("text") in LABELS["browser_recover"] for n in initial),
                "A previous owner hold is active. The runner never ends a hold.")
        require(any(n.get("text") == "0" or re.search(r"\b0\s*/\s*3\b", n.get("content-desc", ""))
                    for n in initial), "Start with zero tabs on a dedicated test device")
        require(any(n.get("class", "").endswith("EditText") and n.get("focused") == "true"
                    and n.get("enabled") == "true"
                    for n in initial), "Address field not focused")
        self.passed("Cold start and omnibox focus")
        invalid = "file:///blocked"
        self.omni(invalid)
        require(self.address() == invalid, "Rejected address was erased")
        self.passed("Blocked address retained")
        start = self.omni(self.site.base)
        original = self.event(start, route="", type="tick")
        self.passed(f"Initial URL and live native surface (width={original['width']}, dark={original['dark']})")
        header = self.event(start, type="request", route="")["language"]
        require(header and (not language or header == language), f"Unexpected Accept-Language {header!r}")
        self.passed("Accept-Language " + header)
        self.event(self.web("fixed"), type="fixed")
        self.passed("Fixed bottom control receives touch")
        self.web("field")
        self.shell("input", "text", "test")
        self.event(start, type="input", length=4)
        self.shell("input", "keyevent", "HOME")
        time.sleep(.7)
        self.launch()
        self.event(time.monotonic(), iid=original["iid"], length=4, focused=True)
        self.shell("input", "text", "x")
        self.event(start, type="input", length=5)
        self.passed("Home and launcher preserve form, focus and renderer")
        if "mInputShown=true" in self.shell("dumpsys", "input_method"):
            self.back()
        self.back()
        wait(lambda: ACTIVITY not in self.focus(), "Root Back did not background the task")
        self.launch()
        self.event(time.monotonic(), iid=original["iid"], length=5)
        self.passed("Root Back and launcher preserve form and renderer")
        for button, label in (("al", "alert"), ("co", "confirm"), ("pr", "prompt")):
            start = self.web(button)
            require(any("Fixture " + label in n.get("text", "") for n in self.xml()), label + " not displayed")
            self.back()
            self.event(start, type=label)
            self.passed(label + " shown and dismissed")
        self.web("file")
        wait(lambda: ACTIVITY not in self.focus(), "File picker did not open")
        self.back()
        wait(lambda: ACTIVITY in self.focus(), "Picker did not return")
        self.passed("File picker and cancellation")
        self.web("image", hold=True)
        self.native("browser_new_link")
        self.native("browser_save_image")
        self.back()
        self.passed("Link and image long press")
        self.event(self.web("fs"), fullscreen=True)
        require(not self.bounds("EditText"), "Toolbar still visible in fullscreen")
        self.back()
        self.event(time.monotonic(), fullscreen=False)
        self.passed("Fullscreen and Back")
        self.event(self.web("push"), type="push")
        require(self.address().endswith("/spa"), "SPA address is stale")
        self.back()
        self.event(time.monotonic(), route="", iid=original["iid"])
        self.passed("SPA address and same-document history")
        self.event(self.web("blank"), route="popup", type="tick")
        self.back()
        self.event(time.monotonic(), route="", iid=original["iid"])
        self.passed("Popup Back selects opener")
        self.web("tel")
        self.native("browser_open_external")
        self.back()
        self.passed("External link asks before leaving")
        self.event(self.web("intent"), route="fallback", type="tick")
        self.back()
        self.event(time.monotonic(), route="", type="tick")
        self.passed("Missing intent package uses checked fallback")
        self.web("dl")
        wait(lambda: self.site.name in self.shell("content", "query", "--uri", "content://media/external/downloads",
             "--projection", "_display_name", "--where", f"_display_name='{self.site.name}' AND is_pending=0"),
             "No published download")
        self.passed("Completed attachment in Downloads")
        self.event(self.web("slow"), route="hang", type="tick")
        require(self.bounds("ProgressBar"), "No loading progress")
        self.back()
        self.event(time.monotonic(), route="", type="tick")
        self.event(self.web("slow"), route="hang", type="tick")
        self.event(self.omni(self.site.base + "next"), route="next", type="tick")
        self.event(self.web("slow"), route="hang", type="tick")
        require(self.bounds("ProgressBar"), "No progress on repeated navigation")
        self.tap(self.toolbar("tabs"))
        wait(lambda: self.bounds("ScrollView"), "Tab sheet blocked during load", 2)
        self.back()
        self.tap(self.toolbar("menu"))
        wait(lambda: self.bounds("ScrollView"), "Overflow blocked during load", 2)
        self.back()
        self.tap(self.native("browser_stop_loading"))
        wait(lambda: not self.bounds("ProgressBar"), "Stop did not finish", 2)
        self.passed("16 s image load allows Back, another URL, sheets and Stop")
        self.tap(self.toolbar("menu"))
        self.tap(self.native("browser_close_all"))
        self.native("browser_confirm_close")
        self.back()
        self.event(time.monotonic(), route="hang", type="tick")
        self.passed("Close all asks first and Cancel preserves the page")


def main():
    parser = options()
    parser.add_argument("--serial", required=True, help="An unlocked, dedicated adb device")
    parser.add_argument("--language", help="Exact expected Accept-Language header")
    args = parser.parse_args()
    with Fixture(args.host, args.port) as site:
        threading.Thread(target=site.serve_forever, daemon=True).start()
        phone = Phone(args.serial, site)
        try:
            phone.run(args.language)
        except (AssertionError, KeyError, IndexError, StopIteration, ET.ParseError, subprocess.SubprocessError) as exc:
            print(f"FAIL after {phone.count}/20: {exc or type(exc).__name__}", file=sys.stderr)
            return 1
        finally:
            site.shutdown()
    return 0


if __name__ == "__main__":
    sys.exit(main())
