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

- IntelliJ IDEA's MCP tools (see [IntelliJ's tools in the sandbox](docs/coding-agents.md#intellijs-tools-in-the-sandbox)) only work on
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
matches commands by their beginning only. To limit what an agent can do, run it in a Docker Sandbox, with the kits in
[.agents/sandbox](.agents/sandbox). [Working with coding agents](docs/coding-agents.md) on the documentation site
describes how to create the sandboxes, with or without ACP for an editor such as JetBrains Air, set them up and run the
agents in them, with IntelliJ's tools or access to the web, and what that lets an agent do.
