"""重新生成 README 的界面截图（docs/images/*.png，2160x1350）。

需要：演示数据（./start.sh 默认会生成）、Playwright（pip install playwright），以及一个 Chromium 内核的浏览器：
    python scripts/readme_screenshots.py                     # 用 Playwright 自带的 Chromium（playwright install chromium）
    python scripts/readme_screenshots.py --chrome "C:/Program Files/Google/Chrome/Application/chrome.exe"

演示企业接入了自己的模型时，截图里的接口地址、对话模型和密钥尾号会在浏览器里换成示例值（不改数据库），
避免把真实的服务商地址带进仓库。
"""
from __future__ import annotations

import argparse
import re
from pathlib import Path

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "docs" / "images"
#: 1440x900 视口、1.5 倍像素 = 2160x1350
VIEWPORT = {"viewport": {"width": 1440, "height": 900}, "device_scale_factor": 1.5}
#: 演示数据里带多轮追问和引用的会话（赵宇：出差去上海住宿标准是多少？）与公司制度库
CHAT_TITLE = "出差去上海住宿标准是多少？"
KB_NAME = "公司制度库"


def login(page, base: str, tenant: str, user: str, password: str) -> None:
    page.goto(base + "/login")
    page.fill("#auth-tenant", tenant)
    page.fill("#auth-username", user)
    page.fill("#auth-password", password)
    page.click("button[type=submit]")
    page.wait_for_url(lambda url: "/login" not in url, timeout=15000)


def settle(page, ms: int = 2200) -> None:
    page.wait_for_load_state("networkidle")
    page.wait_for_timeout(ms)  # 进场动效、数字滚动、图表生长


def api(page, path: str):
    """以当前登录身份调用接口（令牌在 localStorage）。"""
    return page.evaluate("""async (path) => {
        const r = await fetch(path, {headers: {Authorization: 'Bearer ' + localStorage.getItem('zhiwei.token')}});
        return (await r.json()).data;
    }""", path)


def mask_provider(route) -> None:
    response = route.fetch()
    body = re.sub(r'("llmBaseUrl":")https?://[^"/]+', r'\1https://api.example.com', response.text())
    body = re.sub(r'("model":")(?!offline)[^"]+', r'\1deepseek-chat', body)
    body = re.sub(r'"apiKeyHint":"[^"]*"', '"apiKeyHint":"sk-…8f2a"', body)
    route.fulfill(response=response, body=body)


def main() -> None:
    parser = argparse.ArgumentParser(description="重新生成 README 截图")
    parser.add_argument("--base", default="http://127.0.0.1:8686", help="知微地址")
    parser.add_argument("--chrome", help="本机 Chrome / Edge 路径；不填用 Playwright 自带的 Chromium")
    args = parser.parse_args()
    base = args.base.rstrip("/")

    with sync_playwright() as p:
        browser = p.chromium.launch(executable_path=args.chrome) if args.chrome else p.chromium.launch()

        page = browser.new_page(**VIEWPORT)
        page.goto(base + "/login")
        settle(page, 4500)  # 登录页首屏动画
        page.screenshot(path=str(OUT / "login.png"))
        page.close()

        # 普通员工：对话、知识库、用量
        page = browser.new_page(**VIEWPORT)
        login(page, base, "yunfan", "zhao_yu", "Demo@123456")
        conversations = api(page, "/api/conversations?page=1&size=50")["records"]
        conversation = next(c for c in conversations if c["title"] == CHAT_TITLE)
        page.goto(f"{base}/app/chat/{conversation['id']}")
        settle(page)
        page.screenshot(path=str(OUT / "chat.png"))
        bases = api(page, "/api/knowledge/bases")
        kb = next(b for b in bases if b["name"] == KB_NAME)
        page.goto(f"{base}/app/knowledge/{kb['id']}")
        settle(page)
        page.screenshot(path=str(OUT / "knowledge.png"))
        page.goto(base + "/app/usage")
        settle(page)
        page.screenshot(path=str(OUT / "usage.png"))
        page.close()

        # 企业管理员：概览、Agent 配置（滚到模型服务）
        page = browser.new_page(**VIEWPORT)
        page.route("**/api/admin/agent-config**", mask_provider)
        login(page, base, "yunfan", "zhou_my", "Demo@123456")
        page.goto(base + "/admin")
        settle(page, 2800)
        page.screenshot(path=str(OUT / "admin-dashboard.png"))
        page.goto(base + "/admin/agent")
        settle(page)
        page.locator(".provider-card").scroll_into_view_if_needed()
        page.evaluate("window.scrollBy(0, -90)")
        page.wait_for_timeout(500)
        page.screenshot(path=str(OUT / "admin-agent.png"))
        browser.close()
    print("已更新", ", ".join(sorted(f.name for f in OUT.glob("*.png"))))


if __name__ == "__main__":
    main()
