"""Decode the complete response or render the connector's declared public chapter."""
import json
import base64
import hashlib
import io
import os
import sys
from urllib.parse import urlsplit

def render(url, selector, expected=""):
    from playwright.sync_api import sync_playwright
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel=os.environ.get("HEALTH_BROWSER_CHANNEL"))
        page = browser.new_page()
        response = page.goto(url, wait_until="domcontentloaded", timeout=35000)
        if response is None or not response.ok:
            raise ValueError(f"Publisher browser returned HTTP {response.status if response else 'unknown'}")
        if urlsplit(page.url).netloc != urlsplit(url).netloc:
            raise ValueError("Chapter left publisher origin")
        nodes = page.locator(selector)
        # Some public readers append the remaining rows only as the visitor scrolls.
        for step in range(40):
            if nodes.count():
                break
            if urlsplit(page.url).netloc != urlsplit(url).netloc:
                raise ValueError("Chapter left publisher origin")
            if step >= 4:
                page.mouse.wheel(0, 560)
            page.wait_for_timeout(400)
        if not nodes.count():
            raise ValueError("No complete public page layout. The site may require interactive verification.")
        if not nodes.first.evaluate("node => node instanceof HTMLImageElement"):
            render_slots(page, url, nodes, expected, selector)
            return
        previous = []
        stable = 0
        for _ in range(40):
            if urlsplit(page.url).netloc != urlsplit(url).netloc:
                raise ValueError("Chapter left publisher origin")
            images = page.locator(selector).evaluate_all("""nodes => nodes.map(img => {
                const raw = img.dataset.url || img.dataset.src || img.dataset.original || img.dataset.lazySrc || img.currentSrc || img.src;
                return raw ? new URL(raw, document.baseURI).href : "";
            })""")
            if (0 < len(images) <= 2000 and (not expected or len(images) == int(expected))
                    and all(urlsplit(i).scheme == "https" for i in images)):
                stable = stable + 1 if images == previous else 0
                if stable >= 3:
                    print(json.dumps(images))
                    return
            previous = images
            page.wait_for_timeout(400)
        raise ValueError("Public reader did not expose a stable page list")

def render_slots(page, url, containers, expected, selector):
    from PIL import Image
    containers.first.wait_for(state="attached", timeout=16000)
    page.wait_for_timeout(500)
    count = containers.count()
    if count not in range(1, 2001) or expected and count != int(expected):
        raise ValueError("Invalid reader slot count")
    images = []
    for index in range(count):
        if urlsplit(page.url).netloc != urlsplit(url).netloc:
            raise ValueError("Chapter left publisher origin")
        slot = containers.nth(index)
        slot.scroll_into_view_if_needed()
        # Lazy rows may already contain an image while the publisher is still
        # applying its visible layout. Wait for a surface before classifying it.
        slot.locator("img:visible, canvas:visible").first.wait_for(state="visible", timeout=12000)
        image = slot.locator("img")
        src = ""
        if image.count() == 1 and image.is_visible():
            image.evaluate("node => node.decode()")
            src = image.evaluate("node => node.currentSrc || node.src")
        elif not slot.locator("canvas:visible").count():
            raise ValueError("No visible page surface")
        scheme = urlsplit(src).scheme
        if slot.locator("canvas").count():
            # Sites may release canvases above and below the viewport. Visit each layer in turn.
            digest = hashlib.sha256(src.encode())
            layers = slot.locator("canvas")
            for layer_index in range(layers.count()):
                layer = layers.nth(layer_index)
                layer.evaluate("c => c.scrollIntoView({block:'center',behavior:'instant'})")
                page.wait_for_function(
                    """([selector, i, k]) => {
                        const c = document.querySelectorAll(selector)[i]?.querySelectorAll('canvas')[k];
                        return c?.width && c.height && c.offsetHeight &&
                            !(c.width === 300 && c.height === 150 && Math.abs(c.offsetWidth / c.offsetHeight - 2) > .05);
                    }""", arg=[selector, index, layer_index], timeout=12000)
                if urlsplit(page.url).netloc != urlsplit(url).netloc:
                    raise ValueError("Chapter left publisher origin")
                composite = layer.screenshot(timeout=12000)
                with Image.open(io.BytesIO(composite)) as decoded:
                    decoded.load()
                    if min(decoded.size) <= 1:
                        raise ValueError("Empty composed layer")
                digest.update(composite)
            images.append("verified-image:" + digest.hexdigest())
        elif scheme == "https":
            images.append(src)
        elif scheme == "blob" and urlsplit(src[5:]).netloc == urlsplit(url).netloc:
            data = image.evaluate("""async node => {
                const blob = await (await fetch(node.currentSrc || node.src)).blob();
                if (blob.size > 32 * 1024 * 1024 || !blob.type.startsWith('image/')) throw Error('Invalid image blob');
                return await new Promise((resolve, reject) => {
                    const reader = new FileReader();
                    reader.onload = () => resolve(reader.result.split(',')[1]);
                    reader.onerror = reject;
                    reader.readAsDataURL(blob);
                });
            }""")
            binary = base64.b64decode(data, validate=True)
            with Image.open(io.BytesIO(binary)) as decoded:
                decoded.load()
                if min(decoded.size) <= 1:
                    raise ValueError("Empty rendered page")
            images.append("verified-image:" + hashlib.sha256(binary).hexdigest())
        else:
            raise ValueError("Unsupported rendered image")
    if count != containers.count():
        raise ValueError("Reader changed its page count")
    print(json.dumps(images))

if sys.argv[1] == "decode":
    from PIL import Image
    with Image.open(sys.argv[2]) as image:
        image.verify()
    with Image.open(sys.argv[2]) as image:
        image.load()
        if min(image.size) <= 1:
            raise ValueError("Empty page or tracking pixel")
elif sys.argv[1] == "render":
    if selector := os.environ.get("PYRA_HEALTH_READER_SELECTOR"):
        render(sys.argv[2], selector, sys.argv[3])
    else:
        render(*sys.argv[2:])
else:
    raise ValueError("Unknown operation")
