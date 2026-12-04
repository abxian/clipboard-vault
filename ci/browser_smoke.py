"""Exercise the web workspace against a disposable local database."""
import os
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path
from urllib.request import urlopen

from playwright.sync_api import expect, sync_playwright


def smoke(page, origin, password):
    page.goto(origin)
    page.get_by_label("工作区访问密钥").fill(password)
    page.get_by_role("button", name="进入剪贴匣").click()
    expect(page.get_by_role("heading", name="同步历史")).to_be_visible()
    assert page.evaluate("document.documentElement.scrollWidth === innerWidth")

    editor = page.get_by_label("待同步文本")
    send = page.get_by_role("button", name="发送", exact=True)
    for text in ("跨平台剪贴测试 🌿", "Sorting marker"):
        editor.fill(text)
        send.click()
        expect(page.get_by_role("status")).to_have_text("已发送")
    rows = page.locator("article")
    expect(rows).to_have_count(2)
    expect(rows.first).to_contain_text("Sorting marker")

    first_clip = rows.filter(has_text="跨平台剪贴测试")
    first_clip.get_by_role("button", name="收藏", exact=True).click()
    expect(first_clip.get_by_role("button", name="取消收藏")).to_be_visible()
    editor.fill("跨平台剪贴测试 🌿")
    send.click()
    expect(page.get_by_role("status")).to_have_text("已存在，已移到顶部")
    expect(rows).to_have_count(2)
    expect(rows.first).to_contain_text("跨平台剪贴测试")
    expect(first_clip.get_by_role("button", name="取消收藏")).to_be_visible()

    page.get_by_label("历史排序").select_option("oldest")
    expect(rows.first).to_contain_text("Sorting marker")
    page.get_by_label("历史排序").select_option("pinned")
    expect(rows.first).to_contain_text("跨平台剪贴测试")
    page.get_by_label("仅收藏").check()
    expect(rows).to_have_count(1)
    page.get_by_label("搜索历史").fill("absent")
    expect(page.get_by_text("没有匹配的记录")).to_be_visible()


def run(browser_engine):
    server_path = Path(__file__).resolve().parents[1] / "server" / "app.py"
    with tempfile.TemporaryDirectory() as data:
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            port = listener.getsockname()[1]
        origin = f"http://127.0.0.1:{port}"
        env = dict(os.environ, CLIP_DATA=data, CLIP_BIND="127.0.0.1", CLIP_PORT=str(port), CLIP_ORIGIN=origin)
        command = [sys.executable, str(server_path)]
        password = subprocess.check_output(command + ["init"], env=env, text=True).strip()
        server = subprocess.Popen(command + ["serve"], env=env)
        try:
            for attempt in range(40):
                try:
                    with urlopen(origin + "/healthz", timeout=1) as response:
                        assert response.status == 200
                    break
                except OSError:
                    if server.poll() is not None or attempt == 39:
                        raise
                    time.sleep(0.15)
            profiles = [None]
            if browser_engine == "webkit":
                profiles.append("iPhone 15")
            elif sys.platform.startswith("linux"):
                profiles.append("Pixel 7")
            with sync_playwright() as playwright:
                browser = getattr(playwright, browser_engine).launch()
                for profile in profiles:
                    context = browser.new_context(**(playwright.devices[profile] if profile else {}))
                    try:
                        smoke(context.new_page(), origin, password)
                        print(f"Passed {browser_engine}: {profile or 'desktop'}", flush=True)
                    finally:
                        context.close()
                    # Each profile uses a distinct fresh set of test records.
                    # Reset through the API while the same disposable service is running.
                    client = playwright.request.new_context(base_url=origin, extra_http_headers={"Origin": origin})
                    try:
                        assert client.post("/api/login", data={"password": password}).ok
                        for clip in client.get("/api/clips").json():
                            assert client.delete(f"/api/clips/{clip['id']}").ok
                    finally:
                        client.dispose()
                browser.close()
        finally:
            server.terminate()
            server.wait(timeout=10)


if __name__ == "__main__":
    run(sys.argv[1])
