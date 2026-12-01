# Adds Claude Code's ACP adapter, with Node.js to run it, so that an editor such as JetBrains Air or Zed can talk to
# Claude Code in the sandbox. The adapter and Node.js are installed in a build stage and copied into an empty stage, so
# the kit adds only them and a managed setting of Claude Code.
#
# JetBrains Air passes the agent its server for Air's tools, jetbrains_air_ide, a program on the host that can't start in
# the sandbox, and has no option to leave it out. The setting denies the server, so that Claude Code starts without it,
# instead of the adapter warning in every session that it failed to start. Claude Code reads every file in
# managed-settings.d, so the setting doesn't take the place of other managed settings.
FROM node:24-trixie-slim AS build
ARG ADAPTER_VERSION=0.113.0
RUN npm install --global --prefix /out/opt/claude-acp "@agentclientprotocol/claude-agent-acp@$ADAPTER_VERSION" \
    && cp "$(command -v node)" /out/opt/claude-acp/bin/node \
    && mkdir -p /out/usr/local/bin \
    && ln -s /opt/claude-acp/bin/claude-agent-acp /out/usr/local/bin/claude-agent-acp \
    && ln -s /opt/claude-acp/bin/node /out/usr/local/bin/node \
    && mkdir -p /out/etc/claude-code/managed-settings.d \
    && echo '{"deniedMcpServers": [{"serverName": "jetbrains_air_ide"}]}' \
       > /out/etc/claude-code/managed-settings.d/jetbrains-air.json

FROM scratch
COPY --from=build /out/ /
