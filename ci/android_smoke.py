"""Exercise the Android debug APK and a disposable Clipboard Vault server."""
import http.cookiejar
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.request
import xml.etree.ElementTree as ET

HOST = "http://127.0.0.1:18798"
PACKAGE = "io.github.abxian.clipboardvault"
ACTIVITY = PACKAGE + "/.MainActivity"
SAMPLE = "ClipboardAndroidSmoke"
client = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))


def api(path, data=None, method=None):
    payload = None if data is None else json.dumps(data).encode()
    req = urllib.request.Request(HOST + path, data=payload, method=method,
                                 headers={"Origin": HOST, "Content-Type": "application/json"})
    with client.open(req, timeout=4) as response:
        content = response.read()
        return json.loads(content) if content else None


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True, stderr=subprocess.STDOUT, timeout=35)


def find(value, field="text", timeout=25):
    limit = time.monotonic() + timeout
    while time.monotonic() < limit:
        try:
            adb("shell", "uiautomator", "dump", "/sdcard/clipboard-window.xml")
            xml = ET.fromstring(adb("shell", "cat", "/sdcard/clipboard-window.xml"))
        except (subprocess.SubprocessError, ET.ParseError):
            time.sleep(0.4)
            continue
        for node in xml.iter("node"):
            if node.get(field) == value:
                return node
        time.sleep(0.2)
    raise AssertionError(f"Android UI did not show {field} {value!r}")


def tap(node):
    x, y, ex, ey = map(int, re.findall(r"\d+", node.get("bounds")))
    adb("shell", "input", "tap", str((x + ex) // 2), str((y + ey) // 2))


def enter(id, text):
    tap(find(PACKAGE + ":id/" + id, "resource-id"))
    adb("shell", "input", "text", text)


with tempfile.TemporaryDirectory() as directory:
    env = dict(os.environ, CLIP_DATA=directory, CLIP_PORT="18798", CLIP_ORIGIN=HOST)
    command = [sys.executable, "server/app.py"]
    password = subprocess.check_output(command + ["init"], env=env, text=True).strip()
    server = subprocess.Popen(command + ["serve"], env=env)
    try:
        for attempt in range(30):
            try:
                api("/healthz")
                break
            except OSError:
                if attempt == 29:
                    raise
                time.sleep(0.15)
        api("/api/login", {"password": password})
        token = api("/api/devices", {"label": "Android CI"})["token"]
        adb("install", "-r", "android/app/build/outputs/apk/debug/app-debug.apk")
        adb("shell", "am", "start", "-W", "-n", ACTIVITY)
        enter("origin", "http://10.0.2.2:18798")
        enter("token", token)
        tap(find(PACKAGE + ":id/connect", "resource-id"))
        find("已连接")
        for expected in ("已发送", "已存在，已移到顶部"):
            adb("shell", "am", "start", "-W", "-n", ACTIVITY, "-a", "android.intent.action.SEND",
                "-t", "text/plain", "--es", "android.intent.extra.TEXT", SAMPLE)
            find(SAMPLE)
            tap(find(PACKAGE + ":id/send", "resource-id"))
            find(expected)
            records = api("/api/clips")
            assert len(records) == 1 and records[0]["text"] == SAMPLE
        tap(find(SAMPLE))
        find("已复制到本机")
        enter("search", "androidsmoke")
        find("androidsmoke")
        adb("shell", "input", "keyevent", "4")
        find(SAMPLE)
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", "am", "start", "-W", "-n", ACTIVITY)
        find(SAMPLE)
        def clipboard_fixture(text, sensitive=False):
            adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.ClipboardFixtureActivity",
                "--es", "text", text, "--ez", "sensitive", str(sensitive).lower())

        def records():
            return {clip["text"]: clip for clip in api("/api/clips")}

        def assert_absent(text):
            for _ in range(6):
                assert text not in records()
                time.sleep(0.25)

        clipboard_fixture("DisabledAuto")
        assert_absent("DisabledAuto")
        tap(find(PACKAGE + ":id/auto_upload", "resource-id"))
        find("DisabledAuto")
        clipboard_fixture("ForegroundAuto")
        find("ForegroundAuto")
        assert records()["ForegroundAuto"]["device"] == "Android CI"
        enter("search", "android%scI")
        find("android cI")
        adb("shell", "input", "keyevent", "4")
        find("ForegroundAuto")
        clipboard_fixture("SensitiveAuto", True)
        assert_absent("SensitiveAuto")
        clipboard_fixture(token)
        assert_absent(token)
        sent = records()["ForegroundAuto"]["lastCopied"]
        tap(find("ForegroundAuto"))
        find("已复制到本机")
        time.sleep(1.5)
        assert records()["ForegroundAuto"]["lastCopied"] == sent
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", "am", "start", "-W", "-n", ACTIVITY)
        assert find(PACKAGE + ":id/auto_upload", "resource-id").get("checked") == "true"
        assert records()["ForegroundAuto"]["lastCopied"] == sent
        print("PASS Android emulator: foreground auto-upload, source search, sensitive skip, no history copy loop, persisted switch")
    finally:
        server.terminate()
        server.wait(timeout=10)
