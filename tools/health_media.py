"""Decode the complete response or render the connector's declared public chapter."""
import json
import sys
from urllib.parse import urlsplit

def render(url, selector):
    from playwright.sync_api import sync_playwright
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page()
        page.goto(url, wait_until="domcontentloaded", timeout=35000)
        page.wait_for_selector(selector, state="attached", timeout=16000)
        previous = []
        stable = 0
        for _ in range(40):
            if urlsplit(page.url).netloc != urlsplit(url).netloc:
                raise ValueError("Chapter left publisher origin")
            images = page.locator(selector).evaluate_all("""nodes => nodes.map(img => {
                const raw = img.dataset.src || img.dataset.original || img.dataset.lazySrc || img.currentSrc || img.src;
                return raw ? new URL(raw, document.baseURI).href : "";
            })""")
            if 0 < len(images) <= 2000 and all(urlsplit(i).scheme == "https" for i in images):
                stable = stable + 1 if images == previous else 0
                if stable >= 3:
                    print(json.dumps(images))
                    return
            previous = images
            page.wait_for_timeout(400)
        raise ValueError("Public reader did not expose a stable page list")

if sys.argv[1] == "decode":
    from PIL import Image
    with Image.open(sys.argv[2]) as image:
        image.verify()
    with Image.open(sys.argv[2]) as image:
        image.load()
        if min(image.size) <= 1:
            raise ValueError("Empty page or tracking pixel")
elif sys.argv[1] == "render":
    render(*sys.argv[2:])
else:
    raise ValueError("Unknown operation")
