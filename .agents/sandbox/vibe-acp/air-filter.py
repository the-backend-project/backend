#!/usr/bin/env python3
"""Starts an agent's ACP server without JetBrains Air's server for Air's tools: air-filter.py COMMAND [ARG...]

The claude-acp and vibe-acp kits each have a copy of this file, as a kit's image is built from its own directory. Keep
the two the same.

Air passes every agent the MCP server jetbrains_air_ide in the session requests (session/new, session/load and the
like), and has no option to leave it out. In the sandbox the server must stay out. It is a program on the host that
can't start there, so the agent would warn in every session that it failed to start. And it must not be made to work:
the program relays to a private MCP server of IntelliJ with a token for the session, and Air opens its sessions there
in a mode in which the IDE runs shell commands and run configurations without asking, as Air asks before each tool call
instead. The agent in the sandbox doesn't ask, so with the token it could run any command on the host. The filter
removes the server, token and all, before the agent's processes see it. Neither agent has a setting that would keep
the token out of them.

ACP over stdio is JSON-RPC with one message per line. Air's messages go through the filter, and a message is
rewritten only when its params have mcpServers with Air's server. The agent's output goes to Air directly.
"""

import json
import signal
import subprocess
import sys

AIR_SERVER = "jetbrains_air_ide"


def without_air_server(line: bytes) -> bytes:
    try:
        message = json.loads(line)
    except ValueError:
        return line
    params = message.get("params") if isinstance(message, dict) else None
    servers = params.get("mcpServers") if isinstance(params, dict) else None
    if not isinstance(servers, list):
        return line
    kept = [server for server in servers if not (isinstance(server, dict) and server.get("name") == AIR_SERVER)]
    if len(kept) == len(servers):
        return line
    params["mcpServers"] = kept
    return json.dumps(message, ensure_ascii=False, separators=(",", ":")).encode() + b"\n"


def main() -> int:
    agent = subprocess.Popen(sys.argv[1:], stdin=subprocess.PIPE)
    for signum in (signal.SIGHUP, signal.SIGINT, signal.SIGTERM):
        signal.signal(signum, lambda received, _: agent.send_signal(received))
    try:
        for line in sys.stdin.buffer:
            agent.stdin.write(without_air_server(line))
            agent.stdin.flush()
    except BrokenPipeError:
        pass
    finally:
        try:
            agent.stdin.close()
        except BrokenPipeError:
            pass
    code = agent.wait()
    return 128 - code if code < 0 else code


if __name__ == "__main__":
    sys.exit(main())
