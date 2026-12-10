# Working with coding agents

A coding agent, such as Claude Code or Mistral Vibe, does the work of an issue from start to end: it reads the issue,
plans the change, writes the code and the documentation, runs the tests and opens a pull request. You decide what to
work on, confirm the plan when it isn't obvious, and review the pull request. Several agents can work at the same time,
each on its own issue. The agents follow the project's conventions in
[AGENTS.md](https://github.com/the-backend-project/backend/blob/main/AGENTS.md), as human contributors do.

## The `/fix` skill

A skill is a set of instructions that an agent follows for a kind of task. The skill
[`/fix`](https://github.com/the-backend-project/backend/tree/main/.agents/skills/fix) takes issue N from the
[project board](https://github.com/orgs/the-backend-project/projects/1) to a pull request: run `/fix N`, or say
"Fix #N". It works on the issues of any repository of the organization that has the skill, the one whose checkout
the agent runs in. The agent assigns the issue to you, moves it to In Progress, names the branch after the issue,
presents its plan, makes the change with its tests and documentation, and opens a pull request that closes the issue.
[Working on issues with a coding agent](https://github.com/the-backend-project/backend/blob/main/CONTRIBUTING.md#working-on-issues-with-a-coding-agent)
describes the steps in detail, and what the skill needs, such as the GitHub CLI.

## Worktrees

To work on several issues at the same time, each agent needs its own copy of the code, on its own branch, and none of
them should touch the main checkout, where you may have work in progress. A
[Git worktree](https://git-scm.com/docs/git-worktree) gives each one that: another working directory with a branch
checked out, which shares the main checkout's repository. You create a worktree for the issue and start the agent in
it. Started in the main checkout, `/fix` stops and asks you to start it in a worktree.

Keep the worktrees in a directory outside the main checkout. One directory can hold the worktrees of several
repositories, as long as a worktree's name says which repository it belongs to:

=== "JetBrains Air"

    In a new session, before the first prompt, open the menu above the prompt that says "Local", and choose
    "New Local Worktree":

    ![The menu above Air's prompt, with "New Local Worktree" chosen](screenshots/air-new-local-worktree.png)

    Air creates the worktree in its own worktree directory, `~/.air/worktrees` by default, and starts the session in
    it. The agent names its branch after the issue.

=== "Terminal"

    Create the worktree from the main checkout, in a directory for worktrees next to it, and start the agent in it:

    ```shell
    cd ~/repos/<repository>
    git fetch origin
    git worktree add --no-track -b issue-N-<slug> ../worktrees/<repository>-issue-N-<slug> origin/main
    cd ../worktrees/<repository>-issue-N-<slug>
    claude    # or vibe
    ```

    Remove it with `git worktree remove ../worktrees/<repository>-issue-N-<slug>` and `git branch -D issue-N-<slug>`, from
    the main checkout, once the pull request is merged.

The worktrees don't belong inside the main checkout, not even in an ignored directory such as `.worktrees`:

- IntelliJ IDEA's MCP tools (see [IntelliJ's tools in the sandbox](#intellijs-tools-in-the-sandbox)) only work on
  projects open in the IDE, and send a call to the open project that contains the path. A worktree under the main
  checkout gets answers from the main checkout, without a word, such as searches that miss classes only the branch has.
  Outside it, the tools fail with "Unable to determine the target project", which is better than a wrong answer. They
  work in a worktree only once it is open as a project of its own, which Air doesn't do, so the agent doesn't rely on
  them for the worktree's code.
- Everything that walks the main checkout also sees a copy of the code for every worktree in it: `grep -r` and `find`,
  the IDE's index and searches, and `git status`, unless each is told to leave the directory out, with `.gitignore`,
  by excluding it in the IDE, and so on.
- Git itself puts worktrees next to the main worktree, not in it: the examples of
  [git worktree](https://git-scm.com/docs/git-worktree) create them with `git worktree add ../hotfix` and `../temp`.

Claude Code and Mistral Vibe ask before they edit files outside the directory they were started in. Started in the
worktree, they don't ask for its files. If you start one elsewhere on the host, add the worktree directory to your own
settings, e.g. `permissions.additionalDirectories` in `~/.claude/settings.json`, since its path differs between
machines. In the sandbox, the agents don't ask.

## Working on a group of repositories

An agent can work on several repositories, and clone a repository it creates. In a [sandbox](#sandboxing) it can do
that only for the repositories in the directories the sandbox mounts, which are fixed when the sandbox is created. So
put the main checkouts of the repositories the agents work on, and their worktrees, in one directory, such as
`~/repos`, and mount that:

```text
~/repos/
├── <repository>/                        # a main checkout
├── <another>/                           # another main checkout
└── worktrees/                           # the worktrees of both
    ├── <repository>-issue-N-<slug>/
    └── <another>-issue-M-<slug>/
```

- A worktree's `.git` file holds the path of its main checkout's `.git`, and the main checkout's `.git` holds the path
  of each of its worktrees. The sandbox mounts directories at the same paths as on the host, so the paths resolve there
  only if the main checkout and its worktrees are all mounted. With one directory for both, they are.
- A repository added later, cloned by you or by the agent, is in the sandbox as soon as it is in the directory, with
  no need to create the sandbox again.
- Worktrees can be in another directory, if the sandbox mounts that as well, such as JetBrains Air's
  `~/.air/worktrees`, where Air creates them (see [Creating the sandbox](#creating-the-sandbox)).
- Everything in the directory is visible to the agent, and can be changed by it, also in repositories you give it no
  issues of: every checkout and worktree, with its unpushed branches and its untracked and ignored files, such as an
  `.env` or the IDE's settings. Keep secrets, and repositories the agents shouldn't see, out of the directory.

To move a main checkout into the directory, move it with `mv` and run `git worktree repair` in its new place, which
points its worktrees back to it, with no agent working in any of them. Move its worktrees with
`git worktree move <worktree> <new-path>` from the main checkout. A worktree moved with `mv` instead is repaired by
giving its new path to `git worktree repair`.

How much an agent can do in a repository depends on what the repository has:

- In any Git repository in the directory, the agent can read and change the code and commit. It can push and open pull
  requests where its GitHub account has access.
- It can build and test the code only with the tools the sandbox has, and the hosts it may reach. The backend kit
  (see [Sandboxing](#sandboxing)) has those of a Java project built with Maven. Another toolchain needs a kit that adds
  it and allows its package registry, or the [web kit](#letting-the-sandbox-reach-the-web).
- An `AGENTS.md` tells the agent the repository's conventions, and how to build and test it.
- [`/fix`](#the-fix-skill) works in a repository that has the skill and belongs to the organization, whose board it
  uses. It skips the steps for what the repository doesn't have, such as architecture rules, a documentation site or an
  issue for dependency updates.

## Sandboxing

The coding agents that work on issues in this repository, Claude Code and Mistral Vibe, are given lists of allowed
commands. These lists are a convenience, not a boundary: an allowed `mvn` runs whatever the
build runs, and Vibe matches commands by their beginning only. To limit what an agent can do, run it in a
[Docker Sandbox](https://docs.docker.com/ai/sandboxes/), a microVM of its own that can write only to the directories
it is given and reach only the hosts that are allowed.

What goes into a sandbox is described by [kits](https://docs.docker.com/ai/sandboxes/customize/): packages of software
and configuration, such as the network rules, described in a YAML file. A sandbox is created from the kit of its agent,
and further kits can be added to it. Both agents run the same way here, with the kit in
[.agents/sandbox/backend](https://github.com/the-backend-project/backend/tree/main/.agents/sandbox/backend), which adds
the JDK, Maven and Graphviz to the agent's image, and the headless Chromium of
[Playwright](https://playwright.dev/python/) in `/opt/playwright`, with which `bin/render-diagram.sh` renders the
diagrams of the docs, Mermaid and Graphviz, to PNG files for the agent to look at. It also allows the hosts the `/fix`
skill needs: Maven Central, GitHub, PyPI (for the docs), unpkg.com (for Mermaid, which the docs load from there) and the
test databases on the host. While the sandbox is installed, it allows the package sources of the agents' images, PyPI
and Playwright's CDN as well. Each agent's kit allows its own API.

Where the steps differ between the agents, they are in a tab for each. Choosing a tab chooses that agent in every
tab on the page.

## Initial setup

Docker Sandboxes run on macOS 14 or later on Apple silicon, Windows 11 and Ubuntu 24.04 or later, and need neither
Docker Desktop nor Docker Engine. Once per machine:

1. Install `sbx` and sign in with a Docker account, see
   [Install Docker Sandboxes](https://docs.docker.com/ai/sandboxes/install/) (on macOS: `brew trust docker/tap`,
   `brew install docker/tap/sbx`, `sbx login`). Local sandboxes are free, also for commercial work, but every sandbox
   needs a signed-in Docker account: Docker ties each sandbox to a person, which its paid organization governance
   builds on, and the sign-in authenticates the pulls of the agents' images from Docker Hub (see
   [Why do I need to sign in?](https://docs.docker.com/ai/sandboxes/faq/)). The CLI sends Docker which commands you
   run, whether they succeeded, how long they took and your Docker username, but not your prompts or code. Turn that
   off with `sbx settings set telemetry.disabled true` and `sbx daemon restart`.
2. Block every host that isn't allowed, and allow kits from this repository:

    ```shell
    sbx policy init deny-all
    sbx settings set kit.allowedSources '["docker.io/","dhi.io/","git+https://github.com/the-backend-project/"]'
    ```

3. Start the test databases on the host with `bin/start-mssql.sh` and `bin/start-postgres.sh`, with Docker or Podman.
   They run on the host, not in the sandbox, because SQL Server can't run in the sandbox on Apple silicon. A script
   run again asks before it replaces the database it started earlier. The kit
   forwards ports 11433 and 15432 in the sandbox to the same ports on the host's `127.0.0.1`, so nothing else on the
   host may listen on them there, such as the port forwarding of another container runtime.

## Creating the sandbox

Create a sandbox for each agent, in one of the two ways below: for the agent's terminal UI only, or also for an editor
that talks to agents over ACP.

!!! info "What a sandbox mounts"

    Either way the sandbox mounts these directories, at the same paths as on the host:

    - The directory with the main checkouts of the repositories and their worktrees, e.g. `~/repos`, laid out as in
      [Working on a group of repositories](#working-on-a-group-of-repositories).
    - With JetBrains Air, the directory where Air creates its worktrees, `~/.air/worktrees` by default, as Air starts
      its sessions there.

    Everything in these directories is visible to the agent, and can be changed by it. With the
    [web kit](#letting-the-sandbox-reach-the-web), the agent can send all of that to the web too.

    A sandbox's workspaces are fixed when it is created. To change them, remove the sandbox with `sbx rm`, create it
    again, with the kits it had, such as [intellij-mcp](#intellijs-tools-in-the-sandbox) and
    [web](#letting-the-sandbox-reach-the-web), and [set it up](#setting-up-the-sandboxes) again, with its secrets and
    git user. It starts with an empty Maven repository.

Set the directories for the commands below, with your own paths. They are created if they don't exist:

```shell
repos=~/repos              # the main checkouts and their worktrees
air=~/.air/worktrees       # Air's worktrees
kit='git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/backend'
mkdir -p "$repos" "$air"
```

The kits are taken from `main` on GitHub rather than from the checkout, which the agent can change. A local path such as
`./.agents/sandbox/backend` works too, e.g. to try a change to a kit, but then an agent in an earlier sandbox could
have changed it.

### Without ACP

For the agents' terminal UIs, which you start with `sbx run`, each sandbox needs only the backend kit. Leave out
`"$air"` if you don't use Air's worktrees:

=== "Claude Code"

    ```shell
    sbx create --name backend-claude --kit "$kit" claude "$repos" "$air"
    ```

=== "Mistral Vibe"

    ```shell
    sbx create --name backend-vibe --kit "$kit" sbx/vibe "$repos" "$air"
    ```

### With ACP

To use an agent in the sandbox from an editor that talks to agents over the
[Agent Client Protocol](https://agentclientprotocol.com), such as JetBrains Air or Zed, the editor starts the agent's
ACP server in the sandbox with `sbx exec -i`. Each agent has a kit that adds its server. Create the sandbox with the
backend kit and the ACP kit. Here `air` must be the directory where the editor creates its worktrees, such as
Air's `~/.air/worktrees`: the editor starts its sessions there, and the agent refuses to start in a directory the
sandbox doesn't have, with the error `cwd does not exist on the machine running the agent`.

=== "Claude Code"

    Docker's [`sbx/claude-acp`](https://hub.docker.com/r/sbx/claude-acp) adds Claude Code's adapter,
    `claude-agent-acp`, and Node.js to run it. The adapter runs the sandbox's own `claude`, so ACP sessions have the
    same version of Claude Code as the terminal UI. Don't pin a version, as for Vibe's image: without a tag, `sbx`
    takes the latest, and Docker publishes a release for each release of the adapter.

    ```shell
    sbx create --name backend-claude --kit "$kit" --kit sbx/claude-acp claude "$repos" "$air"
    ```

    A sandbox that has this repository's earlier `claude-acp` kit must be removed with `sbx rm` and created again: both
    kits keep their metadata in `/usr/share/sandbox/kit/claude-acp`, so Docker's can't be added next to it.

=== "Mistral Vibe"

    [.agents/sandbox/vibe-acp](https://github.com/the-backend-project/backend/tree/main/.agents/sandbox/vibe-acp)
    adds Vibe's server, `/opt/vibe-acp/vibe-acp`, in the release JetBrains Air uses. Vibe's image has an older
    `vibe-acp` of its own, which comes first on the PATH. The kit also makes `auto-approve` Vibe's default agent in the
    sandbox, as `vibe-acp` has no option for it.

    ```shell
    vibe_acp='git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/vibe-acp'
    sbx create --name backend-vibe --kit "$kit" --kit "$vibe_acp" sbx/vibe "$repos" "$air"
    ```

The terminal UI works in these sandboxes too. A sandbox created without ACP gets its ACP kit later with
`sbx kit add <sandbox> <kit>`.


## Setting up the sandboxes

Give each sandbox the GitHub token of the account its agent works as. The sandbox's proxy adds the token to requests to
GitHub, so `git` and `gh` work in the sandbox, but the token itself never enters it and your own login stays out of
reach. `--command` takes a command run on the host that prints the token, for example from a `gh` login of the agent's
account in a configuration directory of its own:

=== "Claude Code"

    ```shell
    sbx secret set github --sandbox backend-claude --command 'GH_CONFIG_DIR=$HOME/.config/gh-claude gh auth token'
    ```

=== "Mistral Vibe"

    ```shell
    sbx secret set github --sandbox backend-vibe --command 'GH_CONFIG_DIR=$HOME/.config/gh-vibe gh auth token'
    ```

An agent works on every repository of the organization and can create new ones, so its token is for all of them: the
classic token of a `gh` login, which has the scopes `repo`, `workflow` and `project`, or a fine-grained token with the
organization as resource owner, "All repositories", and Administration write besides what the `/fix` skill needs. The
token doesn't keep the agent from changing the rules of `main`; its role does. The agent's account is a member of the
organization with Write on every repository, which lets it push branches and open pull requests, but not change a
repository's rulesets or settings, nor delete or transfer a repository or change its visibility. Only a repository the
agent created itself is its own until an owner takes it over, see
[Repositories the agents create](#repositories-the-agents-create).

Each agent also needs access to its model:

=== "Claude Code"

    With a Claude subscription, run `/login` in Claude Code the first time it starts in the sandbox, in the terminal UI
    with `sbx run --name backend-claude`, also if you'll use it over ACP. The sign-in is done on the host, and the
    sandbox doesn't get the token. With an API key instead:

    ```shell
    sbx secret set anthropic --sandbox backend-claude
    ```

=== "Mistral Vibe"

    Create a key under Code > Vibe CLI in the [Mistral console](https://console.mistral.ai), which uses your Mistral
    plan before any pay-as-you-go charges, and give it to the sandbox. Vibe's sign-in in the browser isn't used in the
    sandbox.

    ```shell
    sbx secret set mistral --sandbox backend-vibe
    ```

The commits are made as the user git is configured with in the sandbox, which starts out without one. Set the agent's
account once, in each sandbox:

=== "Claude Code"

    ```shell
    sbx exec backend-claude git config --global user.name <account>
    sbx exec backend-claude git config --global user.email <id>+<account>@users.noreply.github.com
    ```

=== "Mistral Vibe"

    ```shell
    sbx exec backend-vibe git config --global user.name <account>
    sbx exec backend-vibe git config --global user.email <id>+<account>@users.noreply.github.com
    ```

## Running the agents in the terminal

Start the agent's terminal UI in its sandbox, from any directory:

=== "Claude Code"

    ```shell
    sbx run --name backend-claude
    ```

=== "Mistral Vibe"

    ```shell
    sbx run --name backend-vibe
    ```

Stop a sandbox with `sbx stop <sandbox>`, and remove it with `sbx rm <sandbox>`, which also removes the Maven
repository that the sandbox keeps in its own `~/.m2`. `sbx ls` lists the sandboxes and whether they run.

## Running the agents from an editor

In Air, add the agent to `agent_servers` in `~/.jetbrains/acp.json`. With both agents, both entries go in the same
`agent_servers`.

=== "Claude Code"

    ```json
    {
      "agent_servers": {
        "Claude (sandbox)": {
          "command": "/bin/bash",
          "args": ["-c", "exec /opt/homebrew/bin/sbx exec -i backend-claude claude-agent-acp < <(exec /usr/bin/jq -c --unbuffered 'walk(if type == \"object\" and has(\"mcpServers\") then .mcpServers = [] else . end)')"],
          "env": {"PATH": "/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin"},
          "use_idea_mcp": false,
          "use_custom_mcp": false
        }
      }
    }
    ```

=== "Mistral Vibe"

    ```json
    {
      "agent_servers": {
        "Vibe (sandbox)": {
          "command": "/bin/bash",
          "args": ["-c", "exec /opt/homebrew/bin/sbx exec -i backend-vibe /opt/vibe-acp/vibe-acp < <(exec /usr/bin/jq -c --unbuffered 'walk(if type == \"object\" and has(\"mcpServers\") then .mcpServers = [] else . end)')"],
          "env": {"PATH": "/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin"},
          "use_idea_mcp": false,
          "use_custom_mcp": false
        }
      }
    }
    ```

`bash` starts `sbx`, here installed with Homebrew on macOS, with `PATH` having its directory, and `jq` in front of it,
which comes with macOS from version 15 (on macOS 14, `brew install jq` and use `/opt/homebrew/bin/jq`). Start the
session in a worktree in Air's worktree directory, which the sandbox mounts, as the sandbox has only that and the
directory of the repositories. The
IDE's own tools for agents (`use_idea_mcp`) and the MCP servers you added to Air (`use_custom_mcp`) are turned off, as
they run on the host, outside the sandbox.

Air passes the agent its own server for Air's tools, `jetbrains_air_ide`, all the same, and `acp.json` has no option to
leave it out. It is a program on the host, `idea stdioMcpServer`, which relays to a private MCP server of IntelliJ, on
port 64442 or the next free one, with a token for the session. Air's sessions there run shell commands and run
configurations without the IDE asking, whatever the brave mode setting, and the agent in the sandbox calls its tools
without asking, so with the token and a way to that port it could run any command on the host. Nothing in the sandbox
could keep the token from the agent, which has `sudo` there. So `jq` empties `mcpServers` in Air's messages on the host,
before `sbx` takes them into the sandbox: neither the server nor its token gets there. The agent works without the
server, without warning that it failed to start, and `/fix` can't name the session after the issue, which it tells
you. A message that isn't valid JSON stops `jq`, which ends the session rather than letting it through.

Keep the filter in `acp.json`, rather than in a script in the checkout: Air runs it on the host, and the agent can
change the checkout. Starting `sbx` without it would bring the token into the sandbox. The network policy is a second
line: no kit allows the private port, and IntelliJ's public MCP server, which the intellij-mcp kit below allows, ignores
the token. Don't allow the private port in a sandbox, nor every port of the host's `localhost`, as `**` or a rule for
`localhost`, `host.docker.internal` or `127.0.0.1` without a port would, and dismiss the approvals that `sbx policy
approval ls` shows for it, which a blocked request leaves behind.

## IntelliJ's tools in the sandbox

IntelliJ IDEA's MCP server (Settings > AI > MCP Server) gives agents the IDE's tools, such as finding symbols, the
problems of a file, inspections, renaming, run configurations, the debugger and the database tools. Besides the
program that `use_idea_mcp` starts, it answers over HTTP on the host, which the sandbox can reach. The kit
[.agents/sandbox/intellij-mcp](https://github.com/the-backend-project/backend/tree/main/.agents/sandbox/intellij-mcp) allows its port, 64342, and at every start of the sandbox
adds it as `intellij`, at `http://host.docker.internal:64342/stream`, to the user configuration of the agent the sandbox
has: with `claude mcp add` for Claude Code, and in `~/.vibe/config.toml` for Vibe. Add it to either sandbox with a
further `--kit` when you create it, or later, and restart the sandbox:

=== "Claude Code"

    ```shell
    sbx kit add backend-claude 'git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/intellij-mcp'
    ```

=== "Mistral Vibe"

    ```shell
    sbx kit add backend-vibe 'git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/intellij-mcp'
    ```

The tools act in the IDE on the host, outside the sandbox: they can change the project's files, run its run
configurations and database queries, and debug. Keep "Run shell commands or run configurations without confirmation
(brave mode)" on that settings page turned off, so the IDE asks you before it runs one. IntelliJ takes another port
when 64342 is in use: "Copy HTTP Stream Config" on the settings page shows the port it has, which you give the kit with
`--kit-arg port=<port>` when you create the sandbox.

## What the agents can do in the sandbox

In the sandbox both agents start without asking before they run a command, Claude Code with
`--dangerously-skip-permissions` and Vibe with its `auto-approve` agent, as the sandbox is what limits them. What the
agent's GitHub account can do still matters: the rules of `main` require a pull request and refuse force pushes, but a
branch that has been pushed can be force-pushed by any account that can write to the repository. `mvn deploy` fails, as
the sandbox can't reach where the artifacts are deployed. `sbx policy log <sandbox>` shows the requests the sandbox
made and those it blocked, and `sbx policy allow network --sandbox <sandbox> <host>:443` allows another host.

## Repositories the agents create

The organization is on GitHub's Free plan, which doesn't enforce organization rulesets, so each repository has rulesets
of its own. Whoever creates a repository becomes its admin and could change or delete them. An agent that creates a
repository tells you so, as [AGENTS.md](https://github.com/the-backend-project/backend/blob/main/AGENTS.md) asks.
Until an owner of the organization takes it over, the agent can merge or force-push to `main` of the new repository
and change its settings. The other repositories aren't affected, as the agent has only Write there.

The agent clones the new repository next to the other main checkouts, where the sandbox has it and you have it on
the host too (see [Working on a group of repositories](#working-on-a-group-of-repositories)).

To take a repository over, an owner, here with `gh`:

1. Lowers the agent's role on it to Write:

    ```shell
    gh api -X PUT repos/the-backend-project/<repo>/collaborators/<agent> -f permission=push
    ```

2. Adds the rulesets that `backend` has. `gh api repos/the-backend-project/backend/rulesets` lists them. Export each
   one without the fields that belong to `backend`'s ruleset, and create it in the new repository:

    ```shell
    gh api repos/the-backend-project/backend/rulesets/<id> \
      --jq 'del(.id, .node_id, .source, .source_type, ._links, .created_at, .updated_at, .current_user_can_bypass)' \
      > ruleset.json
    gh api -X POST repos/the-backend-project/<repo>/rulesets --input ruleset.json
    ```

    The ruleset that requires status checks has to name the new repository's own checks: edit
    `required_status_checks` in the file before creating it.

3. Checks what the agent could change while it was admin: the repository's settings, collaborators, deploy keys,
   webhooks and secrets.

If the organization moves to GitHub Team, organization rulesets that target all repositories can replace the takeover.

## Letting the sandbox reach the web

The sandbox keeps the host safe, and the role of the agent's GitHub account limits what it can do on GitHub: with Write,
it can't change the rules of `main` (see [Setting up the sandboxes](#setting-up-the-sandboxes)). Then letting the sandbox reach the web, so that the agent can read documentation without your approving each
site, adds little risk. The kit [.agents/sandbox/web](https://github.com/the-backend-project/backend/tree/main/.agents/sandbox/web) allows every host on ports 443 and
80, the ports of the web. Add it like the other kits, when you create the sandbox or later, and accept the wider network
rules that `sbx` shows you:

=== "Claude Code"

    ```shell
    sbx kit add backend-claude 'git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/web'
    ```

=== "Mistral Vibe"

    ```shell
    sbx kit add backend-vibe 'git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/web'
    ```

`sbx kit add` recreates the sandbox's container, so the rules apply without a restart. The `deny-all` policy set in the [initial setup](#initial-setup)
doesn't stand in its way: it only refuses the requests that no rule allows.

The rules can't be limited to reading, so they let the agent send requests anywhere too. The tokens and API keys don't
enter the sandbox, but everything in the [mounted directories](#creating-the-sandbox) does, not only the code that has
been pushed: every checkout of the repositories, with its unpushed branches and worktrees, and untracked
files such as an `.env` or the IDE's settings. Keep secrets out of those directories.
What the kit adds is more pages that can tell the agent what to do, and the agent does it without asking. Four ways
lead from the sandbox to the host, and they are where such instructions could do harm:

- The checkouts are mounted, `.git` included, and the agent can write files there that the host runs later: a hook in
  `.git/hooks`, which git runs at your next commit or checkout, the scripts in `bin`, the files in `test` that set up
  the test databases, the settings in `.mvn`, or run configurations in `.idea`. Read an agent's changes before you run
  anything from its branch, and look at `.git/hooks` now and then.
- The [intellij-mcp](https://github.com/the-backend-project/backend/tree/main/.agents/sandbox/intellij-mcp) kit lets the agent use the IDE on the host. Brave mode covers
  only shell commands and run configurations, not the tools that change files or run SQL queries. Leave out the tools
  you don't want the agent to have under Settings > AI > MCP Server > Exposed Tools, or add the kit only while you need
  it.
- The web kit's rules match the host's `localhost` too, which the sandbox reaches as `host.docker.internal`, on
  ports 443 and 80, so whatever listens there on those ports is open to the agent, such as a local web server. The other
  ports of `localhost` stay closed, except those another kit allows, such as the databases' and IntelliJ's MCP server's.
  Add the kit only while you need it if something on the host listens on port 443 or 80 and acts without asking for
  credentials, or deny the port, for `localhost` and for the address `127.0.0.1`, which also catches other names for
  that address (see `sbx policy deny network --help`). A kit can't be taken out of a sandbox again: that takes `sbx rm`
  and creating the sandbox anew.
- The test databases run on the host, and the backend kit allows their ports. A superuser could reach out of the
  database's container, e.g. with `COPY ... TO PROGRAM` in PostgreSQL, or with streaming jobs in Azure SQL Edge, and
  the container reaches every port of the host's `localhost` through the container runtime, past the sandbox's network
  policy. So the tests log in as `testadmin` and `testlogin`, which may only create schemas and tables in the `work`
  database or use them, and `bin/start-mssql.sh` and `bin/start-postgres.sh` give `sa` and `postgres` a random
  password, used to set up the database and kept only in the container's configuration on the host. This holds only
  while the scripts in `bin` and the files in `test` are as on `main`: changed, they could give the tests' logins more
  rights. The scripts show such changes and ask before they start a database, but an agent could change that check
  too, so read the changes.
