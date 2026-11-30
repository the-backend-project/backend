# Adds Claude Code's ACP adapter, with Node.js to run it, so that an editor such as JetBrains Air or Zed can talk to
# Claude Code in the sandbox. The adapter and Node.js are installed in a build stage and copied into an empty stage, so
# the kit adds only them.
FROM node:24-trixie-slim AS build
ARG ADAPTER_VERSION=0.113.0
RUN npm install --global --prefix /out/opt/claude-acp "@agentclientprotocol/claude-agent-acp@$ADAPTER_VERSION" \
    && cp "$(command -v node)" /out/opt/claude-acp/bin/node \
    && mkdir -p /out/usr/local/bin \
    && ln -s /opt/claude-acp/bin/claude-agent-acp /out/usr/local/bin/claude-agent-acp \
    && ln -s /opt/claude-acp/bin/node /out/usr/local/bin/node

FROM scratch
COPY --from=build /out/ /
