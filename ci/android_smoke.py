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
        adb("shell", "input", "keyevent", "4")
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
        find(SAMPLE)
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", "am", "start", "-W", "-n", ACTIVITY)
        find(SAMPLE)
        print("PASS Android emulator: pair, native share twice, deduplicate, search, copy, restore encrypted login")
    finally:
        server.terminate()
        server.wait(timeout=10)
