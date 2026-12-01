"""Exercise the installed release through Android's accessibility UI on a fresh emulator."""
import re
import subprocess
import time
import xml.etree.ElementTree as ET

def shell(*args):
    return subprocess.check_output(["adb", "shell", *args], text=True)

def locate(label, tap=False):
    deadline = time.monotonic() + 80
    while time.monotonic() < deadline:
        shell("uiautomator", "dump", "/sdcard/notex-ui.xml")
        nodes = ET.fromstring(shell("cat", "/sdcard/notex-ui.xml")).iter("node")
        labels = []
        for node in nodes:
            values = [node.get("text", ""), node.get("content-desc", "")]
            labels.extend(value for value in values if value)
            if any(value.casefold() == label.casefold() for value in values):
                if tap:
                    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.attrib["bounds"]))
                    shell("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                return
        time.sleep(1)
    raise RuntimeError(f"Could not find {label}. Displayed labels: {labels}")

activity = "app.notex/app.notex.vault.presentation.MainActivity"
shell("am", "start", "-W", "-n", activity)
locate("Create New", tap=True)
locate("Create new note", tap=True)
locate("Title", tap=True)
shell("input", "text", "NotexPersistenceCheck")
locate("Save note", tap=True)
locate("Edit note")
shell("am", "force-stop", "app.notex")
shell("am", "start", "-W", "-n", activity)
locate("Total Notes", tap=True)
locate("NotexPersistenceCheck")
print("Verified note persistence after process restart")
