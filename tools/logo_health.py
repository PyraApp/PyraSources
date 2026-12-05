"""Validate source artwork independently from catalogue and chapter availability."""
from concurrent.futures import ThreadPoolExecutor
from io import BytesIO
import json
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import Request, urlopen

from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
MAX_ARTWORK_BYTES = 1024 * 1024


def check(source):
    result = {"id": source["id"], "status": "missing"}
    url = source.get("logoUrl")
    if not url:
        return result
    try:
        request = Request(url, headers={"User-Agent": "Pyra/1.0 (public source logo check)"})
        with urlopen(request, timeout=12) as response:
            if urlsplit(response.url).scheme != "https":
                raise ValueError("The logo redirected away from HTTPS")
            body = response.read(MAX_ARTWORK_BYTES + 1)
        if len(body) > MAX_ARTWORK_BYTES:
            raise ValueError("Artwork exceeds the logo size limit")
        if b"<svg" in body[:1024]:
            result.update(status="ok", format="SVG")
        else:
            with Image.open(BytesIO(body)) as image:
                if min(image.size) < 8:
                    raise ValueError("The logo is too small")
                image.load()
                result.update(status="ok", format=image.format)
    except HTTPError as error:
        result.update(status="failed", error=f"HTTP {error.code}")
    except (OSError, URLError, ValueError) as error:
        result.update(status="failed", error=str(error)[:170])
    return result


def main():
    sources = json.loads((ROOT / "index.json").read_text(encoding="utf-8"))["sources"]
    with ThreadPoolExecutor(max_workers=8) as pool:
        results = list(pool.map(check, sources))
    destination = ROOT / "build/health/logos.json"
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(json.dumps(results, indent=2), encoding="utf-8")
    print(f"{sum(r['status'] == 'ok' for r in results)} of {len(results)} source logos verified")


if __name__ == "__main__":
    main()
