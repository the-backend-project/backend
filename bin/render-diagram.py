"""Renders the Mermaid diagrams of a Markdown file or of a page of the served docs, or an SVG file, to PNG files.

Run it with bin/render-diagram.sh, which finds a Python that has Playwright. See there for the usage.
"""

import argparse
import ipaddress
import os
import re
import sys
from pathlib import Path
from urllib.parse import urljoin, urlparse

from playwright.sync_api import Error, sync_playwright

# The bundle the site loads. Zensical takes Mermaid from unpkg, in the major version given here.
MERMAID = "https://unpkg.com/mermaid@12/dist/mermaid.min.js"

FENCE = re.compile(r"^(?P<indent>[ \t]*)(?P<fence>`{3,}|~{3,})[ \t]*mermaid\b.*$")

PAGE = """<!doctype html>
<html>
<head><meta charset="utf-8"><script src="{mermaid}"></script></head>
<body style="margin: 16px; background: white">
<div class="mermaid"></div>
</body>
</html>
"""


def diagrams(markdown):
    """The Mermaid blocks of a Markdown file, with the line each starts on."""
    found = []
    lines = markdown.splitlines()
    i = 0
    while i < len(lines):
        start = FENCE.match(lines[i])
        if start:
            indent, fence = start.group("indent"), start.group("fence")
            body = []
            i += 1
            while i < len(lines) and not re.match(
                rf"^[ \t]*{re.escape(fence[0])}{{{len(fence)},}}[ \t]*$", lines[i]
            ):
                line = lines[i]
                body.append(line[len(indent):] if line.startswith(indent) else line.lstrip())
                i += 1
            found.append((i - len(body), "\n".join(body)))
        i += 1
    return found


def proxy():
    """The sandbox's proxy, and the hosts reached without it, which Chromium doesn't take from the environment itself."""
    server = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
    if not server:
        return None
    bypass = ["localhost", "127.0.0.1", "[::1]"]
    for host in (os.environ.get("NO_PROXY") or os.environ.get("no_proxy") or "").split(","):
        host = host.strip()
        # Chromium writes an IPv6 address in brackets, as in a URL. Other entries, such as host:port, stay as they are.
        try:
            if ipaddress.ip_address(host).version == 6:
                host = f"[{host}]"
        except ValueError:
            pass
        if host and host not in bypass:
            bypass.append(host)
    return {"server": server, "bypass": ",".join(bypass)}


def pick(items, index, what):
    if index is None:
        return list(enumerate(items, 1))
    if not 1 <= index <= len(items):
        sys.exit(f"There is no diagram {index}: {what} has {len(items)}.")
    return [(index, items[index - 1])]


def render_markdown(browser, args, out):
    path = Path(args.source)
    found = diagrams(path.read_text(encoding="utf-8"))
    if not found:
        sys.exit(f"{path} has no Mermaid diagrams.")
    failed = False
    for n, (line, diagram) in pick(found, args.index, path):
        page = browser.new_page(viewport={"width": args.width, "height": 800}, device_scale_factor=args.scale)
        page.set_content(PAGE.format(mermaid=MERMAID))
        try:
            page.wait_for_function("window.mermaid !== undefined", timeout=30000)
        except Error:
            sys.exit(f"Mermaid didn't load from {MERMAID}. Is unpkg.com allowed?")
        # mermaid.render reports a syntax error, where mermaid.run would draw a picture of a bomb instead.
        error = page.evaluate(
            """async diagram => {
                 mermaid.initialize({ startOnLoad: false });
                 try {
                   const { svg } = await mermaid.render('diagram', diagram);
                   document.querySelector('.mermaid').innerHTML = svg;
                   return null;
                 } catch (e) {
                   return String(e.message || e);
                 }
               }""",
            diagram,
        )
        if error:
            print(f"{path}:{line}: diagram {n}: {error}", file=sys.stderr)
            failed = True
            page.close()
            continue
        target = out / f"{path.stem}-{n}.png"
        page.locator(".mermaid svg").screenshot(path=target)
        print(f"{path}:{line}: diagram {n}: {target}")
        page.close()
    return failed


def render_page(browser, args, out):
    url = args.source if re.match(r"^https?://", args.source) else urljoin(args.base, args.source.lstrip("/"))
    page = browser.new_page(
        viewport={"width": args.width, "height": 1000},
        device_scale_factor=args.scale,
        color_scheme="dark" if args.dark else "light",
    )
    # The theme draws each diagram into a closed shadow root of its .mermaid element, which nothing outside the theme's
    # script can look into. Opening the page's shadow roots instead lets Playwright's CSS selectors reach the diagram.
    page.add_init_script(
        """const attachShadow = Element.prototype.attachShadow;
           Element.prototype.attachShadow = function (init) { return attachShadow.call(this, { ...init, mode: 'open' }); };"""
    )
    try:
        response = page.goto(url)
    except Error as e:
        sys.exit(f"{url} didn't answer ({e.message.splitlines()[0]}). Is bin/serve-docs.sh running?")
    if response is None or not response.ok:
        sys.exit(f"{url} answered {response.status if response else 'nothing'}. Is bin/serve-docs.sh running?")
    # The theme takes the class mermaid off a diagram's block until Mermaid has loaded, so the diagrams are counted in
    # the page as it was served, before it is loaded again, and the blocks looked for once Mermaid has drawn them.
    count = len(re.findall(r'<pre class="mermaid"', response.text()))
    if args.dark:
        # The site doesn't follow the browser's colour scheme, but its own toggle, which it remembers in the browser's
        # storage. The page is loaded again, so that the diagrams are drawn in the dark scheme from the start.
        toggle = page.locator('label[title="Switch to dark mode"]')
        if toggle.count() == 0:
            sys.exit(f"{url} has no toggle titled 'Switch to dark mode', which --dark clicks. Was it renamed?")
        toggle.first.click()
        page.reload()
        if page.locator('[data-md-color-scheme="slate"]').count() == 0:
            sys.exit(f"{url} didn't switch to the dark colour scheme.")
    if count == 0:
        if args.index is None:
            target = out / f"{name(url)}{'-dark' if args.dark else ''}.png"
            page.screenshot(path=target, full_page=True)
            print(f"{url}: no diagrams, whole page: {target}")
            return False
        sys.exit(f"{url} has no Mermaid diagrams.")
    try:
        page.wait_for_function("window.mermaid !== undefined", timeout=30000)
        page.wait_for_function(f"document.querySelectorAll('.mermaid').length >= {count}", timeout=30000)
    except Error:
        sys.exit(f"Mermaid didn't load from {MERMAID}. Is unpkg.com allowed?")
    blocks = page.locator(".mermaid")
    failed = False
    for n, _ in pick(range(count), args.index, url):
        block = blocks.nth(n - 1)
        try:
            block.locator("svg").first.wait_for(timeout=10000)
        except Error:
            # The theme leaves a diagram that Mermaid can't parse as it is, as code, and doesn't say why.
            error = block.evaluate(
                """async block => {
                     try { await mermaid.parse(block.textContent); return 'not drawn'; }
                     catch (e) { return String(e.message || e); }
                   }"""
            )
            print(f"{url}: diagram {n}: {error}", file=sys.stderr)
            failed = True
            continue
        target = out / f"{name(url)}-{n}{'-dark' if args.dark else ''}.png"
        block.scroll_into_view_if_needed()
        block.screenshot(path=target)
        print(f"{url}: diagram {n}: {target}")
    return failed


def render_svg(browser, args, out):
    path = Path(args.source)
    if not path.is_file():
        sys.exit(f"{path} doesn't exist. The diagrams in docs/images are generated by bin/serve-docs.sh.")
    page = browser.new_page(
        viewport={"width": args.width, "height": 1000},
        device_scale_factor=args.scale,
        color_scheme="dark" if args.dark else "light",
    )
    page.goto(path.resolve().as_uri())
    target = out / f"{path.stem}{'-dark' if args.dark else ''}.png"
    # The diagrams have a transparent background. The screenshot keeps the browser's, white or dark, so that the colours
    # show against a background of the colour scheme they are drawn for.
    page.locator("svg").first.screenshot(path=target)
    print(f"{path}: {target}")
    return False


def name(url):
    return urlparse(url).path.strip("/").replace("/", "-") or "index"


def main():
    parser = argparse.ArgumentParser(prog="bin/render-diagram.sh", description=__doc__.splitlines()[0])
    parser.add_argument(
        "source", help="a Markdown file, an SVG file such as one in docs/images, or with --page, a page of the served docs"
    )
    parser.add_argument("index", nargs="?", type=int, help="render only the diagram with this number, from 1")
    parser.add_argument("--page", action="store_true", help="render the diagrams of a page of the served docs")
    parser.add_argument("--base", default="http://localhost:8000/", help="the served docs, for a path given with --page")
    parser.add_argument("--dark", action="store_true", help="with the dark colour scheme, for --page and SVG files")
    parser.add_argument(
        "-o", "--out", default=Path(__file__).resolve().parent.parent / "target/diagrams", type=Path,
        help="the directory for the PNG files, by default target/diagrams in the checkout",
    )
    parser.add_argument("--width", type=int, default=1300, help="the width of the window, in CSS pixels")
    parser.add_argument("--scale", type=float, default=1, help="device pixels per CSS pixel")
    args = parser.parse_args()
    if args.dark and not (args.page or args.source.endswith(".svg")):
        parser.error(
            "--dark is for --page and SVG files. A Markdown file's diagrams are drawn in Mermaid's default style: render"
            " them with --page in the dark colour scheme."
        )
    if args.index is not None and not args.page and args.source.endswith(".svg"):
        parser.error("an SVG file is one diagram, which takes no index.")

    out = args.out
    out.mkdir(parents=True, exist_ok=True)
    with sync_playwright() as playwright:
        try:
            browser = playwright.chromium.launch(proxy=proxy())
        except Error as e:
            sys.exit(
                f"Chromium didn't start: {e.message}\n"
                f"If libraries are missing, install them with `sudo {Path(sys.prefix) / 'bin/playwright'} install-deps "
                "chromium`.\n"
                "On arm64, Playwright itself needs libatomic1 first."
            )
        try:
            if args.page:
                failed = render_page(browser, args, out)
            elif args.source.endswith(".svg"):
                failed = render_svg(browser, args, out)
            else:
                failed = render_markdown(browser, args, out)
        finally:
            browser.close()
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
