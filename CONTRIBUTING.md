# Contributing

Issues and pull requests are welcome. Work in progress is tracked on the
[project board](https://github.com/orgs/the-backend-project/projects/1). The conventions that coding agents follow are in
[AGENTS.md](AGENTS.md), and they apply to human contributors as well.

The project aims for stable, robust and long-lived systems, and it judges changes by that. Read the
[design principles](docs/principles.md) before proposing a larger change.

## Finding your way

### Where to start

* Issues labelled [good first issue](https://github.com/the-backend-project/backend/labels/good%20first%20issue) are
  small and self-contained. The Todo column of the [project board](https://github.com/orgs/the-backend-project/projects/1)
  lists what is planned next.
* To learn the code, read [Getting started](docs/getting-started.md) and the [architecture](docs/architecture.md), and
  then follow the hello world demo (`apps/hello-world`) from `HelloWorld.main` into the core module.
* For a bug, open an issue with a test or the steps that reproduce it. For a larger change, open an issue to agree on
  the approach before writing the code.

### Repository layout

| Path                                                | Contains                                                                         |
|-----------------------------------------------------|----------------------------------------------------------------------------------|
| [core](core)                                        | The state machine, `TransitionModelBuilder` and the interface of the databases   |
| [database-mssql](database-mssql), `database-pgsql-*` | The SQL and driver of each database, and the tests of core that need a database  |
| [http](http)                                        | HTTP messages and clients, shared by the inbox and the outbox                    |
| [http-inbox](http-inbox), [http-outbox](http-outbox) | Receiving and sending HTTP requests as entities                                  |
| [backoffice](backoffice)                            | The web application for looking into the entities of an application              |
| [test-api](test-api)                                | The API for tests to look into and manipulate the database of a state machine    |
| [diagram](diagram)                                  | State, ER and sequence diagrams of entity types, bounded contexts and event logs |
| [doc-diagrams](doc-diagrams)                        | Generates the diagrams of the documentation, from the templates and the apps     |
| [templates](templates)                              | Ready-made models of a domain, such as card payments                             |
| [apps](apps)                                        | The identity provider, the hello world demo and their backoffices, compiled to native executables |
| [deploy](deploy)                                    | Deployment of the apps to Azure Functions with Pulumi                            |
| [docs](docs)                                        | The documentation site, see [Documentation](#documentation)                      |
| [bin](bin), [test](test)                            | Scripts to start the test databases and serve the docs, and the databases' setup |
| [.agents](.agents)                                  | The skills of the coding agents, and the kits for [running them in a sandbox](#running-the-agents-in-a-sandbox) |
| [.mvn/checksums](.mvn/checksums)                    | The pinned checksums of all dependencies, see [below](#dependency-checksums)     |

The [Modules](docs/modules.md) page describes what an application depends on.

### What a pull request needs

* Tests of the changed behaviour, passing on the database modules the change affects.
* The documentation in [docs](docs), the [README](README.md) and this guide updated to match, in the same pull
  request.
* `Closes #N` in the description when it resolves issue N.

## Building

Requires Java 25 and Maven 3.9 or later. The libraries target the latest LTS release of Java, see
[Java version](docs/modules.md#java-version).

The tests need a database. They run on SQL Server by default, which can be started with `bin/start-mssql.sh`. To run
them on PostgreSQL, start it with `bin/start-postgres.sh` and run the build with
`-Ddatabase=pgsql-jdbc -pl '!apps/hello-world,!apps/hello-world-backoffice,!doc-diagrams'`, or with
`-Ddatabase=pgsql-r2dbc` or `-Ddatabase=pgsql-vertx` for its reactive drivers. The hello world demo runs on SQL Server
only, and its backoffice and the doc-diagrams module depend on it, so all three are left out. The tests of the core module that
need a database are run by the database modules, each on its own database.

The modules are built in parallel, one thread per CPU core, as `.mvn/maven.config` sets `-T 1C`. Add `-T 1` to build
them one after the other, e.g. to read the output of one module at a time.

A change seldom needs the whole build. To build and test only what it affects:

- `-pl http-inbox -am` builds the module and the modules it depends on, and runs the tests of all of them. Add `-amd`
  to build and test the modules that depend on it too.
- `-Dtest=HttpInboxTest -Dsurefire.failIfNoSpecifiedTests=false` runs only that test class, or
  `-Dtest='HttpInboxTest#whenRejected*'` some of its methods. The tests of the core module that need a database run in
  the database modules, so run them with e.g. `-pl database-mssql -am -Dtest=ConditionalTriggerTest
  -Dsurefire.failIfNoSpecifiedTests=false`.
- `-rf :http-inbox` resumes a failed build from that module, once the modules before it are installed.

### Dependency checksums

Every artifact Maven resolves (dependencies and plugins) is verified against the SHA-256 checksums pinned in
`.mvn/checksums/checksums.sha256`, and the build fails on a mismatch. CI also fails on an artifact without a pinned
checksum; locally such artifacts are allowed, so IntelliJ IDEA can sync the project (it does not expand
`${maven.multiModuleProjectDirectory}` in `.mvn/maven.config` and therefore never finds the checksums file). To check
for unpinned artifacts locally like CI does, add `-Daether.artifactResolver.postProcessor.trustedChecksums.failIfMissing=true`.

The [Dependency updates](.github/workflows/dependency-updates.yml) workflow looks for newer versions daily and lists
them in an issue labelled `dependencies`, which it keeps up to date while it is open. Updating them takes recording the
checksums, which Dependabot's pull requests can't do, so the project doesn't use Dependabot. `/fix N` on that issue
updates them (see [Working on issues with a coding agent](#working-on-issues-with-a-coding-agent)). The project board's
built-in workflows add a new issue and set its status to Todo, and the workflow moves it to the top of the board with
the token in the repository secret `PROJECT_TOKEN`: a fine-grained personal access token of the organization with read
and write access to its projects. To leave out updates that are
not to be made now, add them to `IGNORED` in the workflow, with the reason. The issue lists them, with how to stop
ignoring them.

To find newer versions of the dependencies and plugins than the poms use (leave out the last option to list the
artifacts in the imported BOMs as well):

```shell
mvn versions:display-dependency-updates versions:display-plugin-updates -DprocessDependencyManagementTransitive=false
```

After adding or upgrading a dependency or plugin, record the new checksums and commit the updated file:

```shell
mvn verify -Daether.artifactResolver.postProcessor.trustedChecksums.record=true
```

The set of resolved artifacts can differ between Maven versions, so record with the Maven version used in CI as well
as your local one if they differ.

## Documentation

The documentation site is built with [Zensical](https://zensical.org) from the Markdown in [docs](docs), with state
diagrams generated by the [doc-diagrams](doc-diagrams) module from the templates and the apps. To preview it locally
with live reload on http://localhost:8000:

```shell
bin/serve-docs.sh
```

This requires Graphviz (`dot`) and Python 3.10 or later in addition to the [build requirements](#building). Zensical is
installed into a `.venv` on first run. Set `PYTHON` to choose another interpreter, set `SKIP_DIAGRAMS=1` to reuse the
diagrams already generated in `docs/images`, or pass `--build` to do a strict build into `site` like CI does.

## Working on issues with a coding agent

The [fix](.agents/skills/fix/SKILL.md) skill takes a GitHub issue from the board to a pull request. It works with
[Claude Code](https://claude.com/claude-code) and [Mistral Vibe](https://github.com/mistralai/mistral-vibe), and needs
the [GitHub CLI](https://cli.github.com) (`gh`), logged in with your account. Run it with `/fix N` (or say "Fix #N"),
where N is the number of the issue, in a worktree of its own (see [Worktrees](#worktrees) below). The agent then:

1. Assigns the issue to you (the user `gh` is logged in as) and moves it to In Progress on the board. If someone else,
   such as another agent's account, is already assigned, it asks you first. Without write access to the repository it
   skips this step, and you work from a fork instead. In JetBrains Air, it also names its session
   `N - <issue title>`, so you can tell the sessions apart in Air's list of agent sessions, or tells you why it
   couldn't.
2. Names the worktree's branch `issue-N-<slug>` and bases it on `main`, if the branch has no commits or changes yet. If
   another worktree or branch for the issue already exists, it asks whether that is your earlier work, since it may
   belong to another agent working on the issue.
3. Presents its plan. If the task is large or the plan is not obvious, it waits for you to confirm or correct the plan
   before starting the work; a trivial fix goes ahead right away.
4. Makes the change and runs the tests of the affected modules, and updates `docs`, the README and this guide to match.
5. Merges or rebases what has landed on main, pushes the branch and opens a pull request that closes the issue.

The agent tells you the worktree's path when it presents its plan and again with the pull request, so you can open
it in your editor; `git worktree list` lists them all. The worktree stays in place for review changes. Remove it once
the pull request is merged.

### Worktrees

`/fix` works in a worktree that you create and start the agent in. It doesn't switch branches in the main checkout,
where you may have work in progress, and each issue gets a directory of its own, so several can be worked on at the
same time. Started in the main checkout, the agent stops and asks you to start it in a worktree.

Keep the worktrees in a directory outside the main checkout, one directory per repository:

- **In JetBrains Air**, choose to work in a new worktree when you start the session. Air creates it in its own
  worktree directory, under `~/.air/worktrees` by default, and the agent names its branch after the issue.
- **Otherwise**, create the worktree from the main checkout, for example in `~/src/backend.worktrees` next to a
  checkout in `~/src/backend`, and start the agent in it:

  ```shell
  git fetch origin
  git worktree add --no-track -b issue-N-<slug> ~/src/backend.worktrees/issue-N-<slug> origin/main
  ```

  Remove it with `git worktree remove ~/src/backend.worktrees/issue-N-<slug>` and `git branch -D issue-N-<slug>` once
  the pull request is merged.

The worktrees don't belong inside the main checkout, not even in an ignored directory such as `.worktrees`:

- IntelliJ IDEA's MCP tools (see [Running the agents in a sandbox](#running-the-agents-in-a-sandbox)) only work on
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

Worktrees made earlier under `.worktrees` in the main checkout, as `/fix` used to, can stay there until their pull
requests are merged. To move one, run `git worktree move .worktrees/issue-N-<slug> ~/src/backend.worktrees/` from the
main checkout, on the host, with no agent working in it.

Claude Code and Mistral Vibe ask before they edit files outside the directory they were started in. Started in the
worktree, they don't ask for its files. If you start one elsewhere on the host, add the worktree directory to your own
settings, e.g. `permissions.additionalDirectories` in `~/.claude/settings.json`, since its path differs between
machines. In the sandbox, the agents don't ask.

The skills are in [.agents/skills](.agents/skills), and both agents read the project's conventions from
[AGENTS.md](AGENTS.md). The project's settings for each agent allow the common commands without asking: Maven (except
deploying), the scripts in [bin](bin), the `git` and `gh` commands that only read, and those the `/fix` workflow
uses to change things: `git branch -m`, `add`, `commit`, `rebase`, `merge` and `push` (but not a force push),
`gh issue edit`, `gh project item-add` and `item-edit`, and `gh pr create`. Commands that can run any code or reach
the network, such as `perl`, `python` or `curl`, still ask, so agents look up dependency updates with the
[versions plugin](#dependency-checksums) instead.

- **Claude Code** reads AGENTS.md through [CLAUDE.md](CLAUDE.md), finds the skills through the symbolic link
  `.claude/skills`, and takes its settings from [.claude/settings.json](.claude/settings.json). Put your own
  permissions and other settings in `.claude/settings.local.json`, which git ignores.
- **Mistral Vibe** takes its settings from [.vibe/config.toml](.vibe/config.toml), which also lets commands run for
  up to an hour, because builds with tests take longer than Vibe's default of five minutes, and lets Vibe edit and
  create files in the working directory without asking, as its `accept-edits` profile does. Vibe loads the project's
  settings and skills only once you trust the folder. It matches commands by their beginning, so it refuses
  `git push --force`, but not a force push with the option after the remote, e.g. `git push origin --force`. Vibe checks each command of a chain
  such as `a && b` against the list, but asks for any command that uses shell variables or command substitution
  (`$(...)`), which is why the `/fix` skill passes values between commands literally. The file lists the migrations Vibe has
  applied to it, so that Vibe doesn't rewrite it. Put your own settings in `~/.vibe/config.toml`, and your own
  instructions, such as how tools get on the PATH, in `~/.vibe/AGENTS.md`. Vibe can't keep the docs server running, so
  `/serve-docs` only does the strict build there; run `bin/serve-docs.sh` yourself for live reload.

### Running the agents in a sandbox

The lists of allowed commands are a convenience, not a boundary: an allowed `mvn` runs whatever the build runs, and Vibe
matches commands by their beginning only. To limit what an agent can do, run it in a
[Docker Sandbox](https://docs.docker.com/ai/sandboxes/), a microVM of its own that can write only to the directories
it is given and reach only the hosts that are allowed. Both agents run in it the same way, with the kit in
[.agents/sandbox/backend](.agents/sandbox/backend), which adds the JDK, Maven and Graphviz to the agent's image and
allows the hosts the `/fix` workflow needs: Maven Central, GitHub, PyPI (for the docs) and the test databases on the
host. Each agent's kit allows its own API.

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

Then create a sandbox for each agent, in one of the two ways below: for the agent's terminal UI only, or also for an
editor that talks to agents over ACP. Either way the sandbox mounts two directories, at the same paths as on the host:
the main checkout (`~/src/backend` below), because the worktrees need its `.git`, and the directory of the
[worktrees](#worktrees), for which the main checkout's `.git` holds the paths. With Air that is Air's worktree
directory, `~/.air/worktrees` by default, otherwise your own, e.g. `~/src/backend.worktrees`. Everything in it is
visible in the sandbox, including worktrees of other repositories. Create the directory first if it doesn't exist.

A sandbox's workspaces are fixed when it is created. To add the worktree directory to a sandbox created with only the
main checkout, remove it with `sbx rm`, create it again and [set it up](#setting-up-the-sandboxes) again. It starts
with an empty Maven repository.

The kits are taken from `main` on GitHub rather than from the checkout, which the agent can change. A local path such as
`./.agents/sandbox/backend` works too, e.g. to try a change to a kit, but then an agent in an earlier sandbox could
have changed it.

#### Creating the sandboxes without ACP

For the agents' terminal UIs, which you start with `sbx run`, each sandbox needs only the backend kit:

```shell
kit='git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/backend'
mkdir -p ~/src/backend.worktrees
sbx create --name backend-claude --kit "$kit" claude ~/src/backend ~/src/backend.worktrees
sbx create --name backend-vibe --kit "$kit" docker.io/sbx/vibe:latest ~/src/backend ~/src/backend.worktrees
```

#### Creating the sandboxes with ACP

To use an agent in the sandbox from an editor that talks to agents over the
[Agent Client Protocol](https://agentclientprotocol.com), such as JetBrains Air or Zed, the editor starts the agent's
ACP server in the sandbox with `sbx exec -i`. Each agent has a kit that adds its server:

- Docker's [`docker.io/sbx/claude-acp`](https://hub.docker.com/r/sbx/claude-acp) adds Claude Code's adapter,
  `claude-agent-acp`, and Node.js to run it. The adapter runs the sandbox's own `claude`, so ACP sessions have the same
  version of Claude Code as the terminal UI. Use `docker.io/sbx/claude-acp:latest` rather than a pinned version, as for
  Vibe's image: Docker publishes a release for each release of the adapter.
- [.agents/sandbox/vibe-acp](.agents/sandbox/vibe-acp) adds Vibe's server, `/opt/vibe-acp/vibe-acp`, in the release
  JetBrains Air uses. Vibe's image has an older `vibe-acp` of its own, which comes first on the PATH. The kit also makes
  `auto-approve` Vibe's default agent in the sandbox, as `vibe-acp` has no option for it.

Create the sandboxes with the backend kit and the ACP kit:

```shell
kit='git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/backend'
vibe_acp='git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/vibe-acp'
mkdir -p ~/src/backend.worktrees
sbx create --name backend-claude --kit "$kit" --kit docker.io/sbx/claude-acp:latest claude ~/src/backend ~/src/backend.worktrees
sbx create --name backend-vibe --kit "$kit" --kit "$vibe_acp" docker.io/sbx/vibe:latest ~/src/backend ~/src/backend.worktrees
```

The terminal UI works in these sandboxes too. A sandbox created without ACP gets its ACP kit later with
`sbx kit add <sandbox> <kit>`. A sandbox that has this repository's earlier `claude-acp` kit must be removed with
`sbx rm` and created again: both kits keep their metadata in `/usr/share/sandbox/kit/claude-acp`, so Docker's can't be
added next to it.

#### Setting up the sandboxes

Give each sandbox the GitHub token of the account its agent works as. The sandbox's proxy adds the token to requests to
GitHub, so `git` and `gh` work in the sandbox, but the token itself never enters it and your own login stays out of
reach. `--command` takes a command run on the host that prints the token, for example from a `gh` login of the agent's
account in a configuration directory of its own:

```shell
sbx secret set github --sandbox backend-claude --command 'GH_CONFIG_DIR=$HOME/.config/gh-claude gh auth token'
sbx secret set github --sandbox backend-vibe --command 'GH_CONFIG_DIR=$HOME/.config/gh-vibe gh auth token'
```

Each agent also needs access to its model:

- **Claude Code** with a Claude subscription: run `/login` in Claude Code the first time it starts in the sandbox, in
  the terminal UI with `sbx run --name backend-claude`, also if you'll use it over ACP. The sign-in is done on the
  host, and the sandbox doesn't get the token. With an API key instead:
  `sbx secret set anthropic --sandbox backend-claude`.
- **Mistral Vibe**: `sbx secret set mistral --sandbox backend-vibe`, with a key created under Code > Vibe CLI in the
  [Mistral console](https://console.mistral.ai), which uses your Mistral plan before any pay-as-you-go charges. Vibe's
  sign-in in the browser isn't used in the sandbox.

The commits are made as the user git is configured with in the sandbox, which starts out without one. Set the agent's
account once, in each sandbox:

```shell
sbx exec backend-claude git config --global user.name <account>
sbx exec backend-claude git config --global user.email <id>+<account>@users.noreply.github.com
```

#### Running the agents in the terminal

Start the agent's terminal UI in its sandbox, from any directory:

```shell
sbx run --name backend-claude
sbx run --name backend-vibe
```

Stop a sandbox with `sbx stop <sandbox>`, and remove it with `sbx rm <sandbox>`, which also removes the Maven
repository that the sandbox keeps in its own `~/.m2`. `sbx ls` lists the sandboxes and whether they run.

#### Running the agents from an editor

In Air, add the agents to `~/.jetbrains/acp.json`:

```json
{
  "agent_servers": {
    "Claude (sandbox)": {
      "command": "/bin/bash",
      "args": ["-c", "exec /opt/homebrew/bin/sbx exec -i backend-claude claude-agent-acp < <(exec /usr/bin/jq -c --unbuffered 'walk(if type == \"object\" and has(\"mcpServers\") then .mcpServers = [] else . end)')"],
      "env": {"PATH": "/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin"},
      "use_idea_mcp": false,
      "use_custom_mcp": false
    },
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
session in a worktree in the directory the sandbox mounts, as the sandbox has only that and the main checkout. The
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

#### IntelliJ's tools in the sandbox

IntelliJ IDEA's MCP server (Settings > AI > MCP Server) gives agents the IDE's tools, such as finding symbols, the
problems of a file, inspections, renaming, run configurations, the debugger and the database tools. Besides the
program that `use_idea_mcp` starts, it answers over HTTP on the host, which the sandbox can reach. The kit
[.agents/sandbox/intellij-mcp](.agents/sandbox/intellij-mcp) allows its port, 64342, and at every start of the sandbox
adds it as `intellij`, at `http://host.docker.internal:64342/stream`, to the user configuration of the agent the sandbox
has: with `claude mcp add` for Claude Code, and in `~/.vibe/config.toml` for Vibe. Add it to either sandbox with a
further `--kit` when you create it, or later, and restart the sandbox:

```shell
sbx kit add backend-claude 'git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/intellij-mcp'
```

The tools act in the IDE on the host, outside the sandbox: they can change the project's files, run its run
configurations and database queries, and debug. Keep "Run shell commands or run configurations without confirmation
(brave mode)" on that settings page turned off, so the IDE asks you before it runs one. IntelliJ takes another port
when 64342 is in use: "Copy HTTP Stream Config" on the settings page shows the port it has, which you give the kit with
`--kit-arg port=<port>` when you create the sandbox.

#### What the agents can do in the sandbox

In the sandbox both agents start without asking before they run a command, Claude Code with
`--dangerously-skip-permissions` and Vibe with its `auto-approve` agent, as the sandbox is what limits them. What the
agent's GitHub account can do still matters: the rules of `main` require a pull request and refuse force pushes, but a
branch that has been pushed can be force-pushed by any account that can write to the repository. `mvn deploy` fails, as
the sandbox can't reach where the artifacts are deployed. `sbx policy log <sandbox>` shows the requests the sandbox
made and those it blocked, and `sbx policy allow network --sandbox <sandbox> <host>:443` allows another host.

#### Letting the sandbox reach the web

The sandbox keeps the host safe, and the agent's GitHub token limits what it can do on GitHub: give it a fine-grained
token for this repository only, without the administration permission, so that it can't change the rules of `main`.
Then letting the sandbox reach the web, so that the agent can read documentation without your approving each
site, adds little risk. The kit [.agents/sandbox/web](.agents/sandbox/web) allows every host on ports 443 and
80, the ports of the web. Add it like the other kits, when you create the sandbox or later, and accept the wider network
rules that `sbx` shows you:

```shell
sbx kit add backend-claude 'git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/web'
```

`sbx kit add` recreates the sandbox's container, so the rules apply without a restart. The `deny-all` policy of step 2
doesn't stand in its way: it only refuses the requests that no rule allows.

The rules can't be limited to reading, so they let the agent send requests anywhere too. The tokens and API keys don't
enter the sandbox, but everything in the mounted checkout does, not only the code that has been pushed: unpushed
branches and worktrees, and untracked files such as an `.env` or the IDE's settings. Keep secrets out of the checkout.
What the kit adds is more pages that can tell the agent what to do, and the agent does it without asking. Four ways
lead from the sandbox to the host, and they are where such instructions could do harm:

- The checkout is mounted, `.git` included, and the agent can write files there that the host runs later: a hook in
  `.git/hooks`, which git runs at your next commit or checkout, the scripts in `bin`, the files in `test` that set up
  the test databases, the settings in `.mvn`, or run configurations in `.idea`. Read an agent's changes before you run
  anything from its branch, and look at `.git/hooks` now and then.
- The [intellij-mcp](.agents/sandbox/intellij-mcp) kit lets the agent use the IDE on the host. Brave mode covers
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
