# Adds Claude Code's ACP adapter, with Node.js to run it, so that an editor such as JetBrains Air or Zed can talk to
# Claude Code in the sandbox. The adapter and Node.js are installed in a build stage and copied into an empty stage, so
# the kit adds only them and a filter in front of the adapter.
#
# claude-agent-acp on the PATH starts the adapter through air-filter.py, which leaves out JetBrains Air's server for
# Air's tools, jetbrains_air_ide (see the script for why). The filter runs on the python3 of Claude Code's image.
FROM node:24-trixie-slim AS build
ARG ADAPTER_VERSION=0.113.0
RUN npm install --global --prefix /out/opt/claude-acp "@agentclientprotocol/claude-agent-acp@$ADAPTER_VERSION" \
    && cp "$(command -v node)" /out/opt/claude-acp/bin/node \
    && mkdir -p /out/usr/local/bin \
    && ln -s /opt/claude-acp/bin/node /out/usr/local/bin/node \
    && printf '#!/bin/sh\nexec /opt/claude-acp/air-filter.py /opt/claude-acp/bin/claude-agent-acp "$@"\n' \
       > /out/usr/local/bin/claude-agent-acp \
    && chmod 755 /out/usr/local/bin/claude-agent-acp
COPY air-filter.py /out/opt/claude-acp/air-filter.py

FROM scratch
COPY --from=build /out/ /
