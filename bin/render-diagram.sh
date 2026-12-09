#!/bin/sh

# Renders Mermaid diagrams to PNG files, so that a new or changed diagram can be looked at before anyone is asked to
# review it. The PNG files go to target/diagrams unless -o says otherwise, and each one's path is printed.
#
#   bin/render-diagram.sh docs/architecture.md           # every Mermaid diagram of a Markdown file
#   bin/render-diagram.sh docs/http-outbox.md 2          # only its second diagram
#   bin/render-diagram.sh --page architecture/           # the diagrams of a page served by bin/serve-docs.sh
#   bin/render-diagram.sh --page http://localhost:8001/scaling/ 1
#   bin/render-diagram.sh --help                         # the other options
#
# A Markdown file's diagrams are drawn on a page of their own, in Mermaid's default style. A page of the docs shows
# them as the site does, with the site's theme. Either way, Mermaid is loaded from unpkg.com, like the site does.
#
# The diagrams are drawn by a headless Chromium, driven with Playwright. The backend kit of the sandboxes installs both
# into /opt/playwright. Elsewhere they are installed into .venv on first run, in the version below, which is the one the
# kit installs.

set -e

PLAYWRIGHT_VERSION=1.65.3

cd "$(dirname "$0")/.."

if [ -x /opt/playwright/bin/python ]; then
  export PLAYWRIGHT_BROWSERS_PATH=/opt/playwright/browsers
  exec /opt/playwright/bin/python bin/render-diagram.py "$@"
fi

if [ ! -x .venv/bin/python ]; then
  python3 -m venv .venv
fi
if [ "$(.venv/bin/python -c 'import playwright, importlib.metadata as m; print(m.version("playwright"))' 2>/dev/null)" \
     != "$PLAYWRIGHT_VERSION" ]; then
  .venv/bin/pip install --quiet "playwright==$PLAYWRIGHT_VERSION"
  .venv/bin/python -m playwright install --only-shell chromium
fi
exec .venv/bin/python bin/render-diagram.py "$@"
