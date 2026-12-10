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
  then follow the hello world demo (`modules/apps/hello-world`) from `HelloWorld.main` into the core module.
* For a bug, open an issue with a test or the steps that reproduce it. For a larger change, open an issue to agree on
  the approach before writing the code.

### Repository layout

Everything Maven builds is in [modules](modules), in a tree of aggregator poms: each directory between the root and a
module has a pom of packaging `pom` that lists the modules below it and has the pom above it as its parent. The root
pom, `backend-parent`, holds the build configuration they share. The directories don't show in the artifact ids, which
stay as they were: `modules/libs/http/inbox` is `http-inbox`, for example.

| Path                                                                        | Contains                                                                         |
|-----------------------------------------------------------------------------|----------------------------------------------------------------------------------|
| [modules/libs/core](modules/libs/core)                                      | The state machine, `TransitionModelBuilder` and the interface of the databases   |
| [modules/libs/database](modules/libs/database)                              | The SQL and driver of each database: `database-mssql`, `database-pgsql-*`        |
| [modules/libs/http](modules/libs/http)                                      | HTTP messages and clients shared by the inbox and the outbox (`http`, in `common`), and receiving and sending HTTP requests as entities (`http-inbox`, `http-outbox`) |
| [modules/libs/backoffice](modules/libs/backoffice)                          | The web application for looking into the entities of an application              |
| [modules/libs/test-api](modules/libs/test-api)                              | The API for tests to look into and manipulate the database of a state machine    |
| [modules/libs/diagram](modules/libs/diagram)                                | State, ER and sequence diagrams of entity types, bounded contexts and event logs |
| [modules/templates](modules/templates)                                      | Ready-made models of a domain, such as card payments                             |
| [modules/tests/core-database](modules/tests/core-database)                  | `core-database-tests`: runs the tests of core that need a database, on the database of `-Ddatabase` |
| [modules/apps](modules/apps)                                                | The identity provider and the hello world demo, each in a directory of its own with its domain and a module per process, the API and the backoffice, compiled to native executables |
| [modules/tools/doc-diagrams](modules/tools/doc-diagrams)                    | Generates the diagrams of the documentation, from the templates, the apps and the modules |
| [modules/tools/deploy](modules/tools/deploy)                                | Deployment of the apps to Azure Functions with Pulumi                            |
| [docs](docs)                                                                | The documentation site, see [Documentation](#documentation)                      |
| [bin](bin), [test](test)                                                    | Scripts to start the test databases and serve the docs, and the databases' setup |
| [.agents](.agents)                                                          | The skills of the coding agents, and the kits for [running them in a sandbox](#running-the-agents-in-a-sandbox) |
| [.mvn/checksums](.mvn/checksums)                                            | The pinned checksums of all dependencies, see [below](#dependency-checksums)     |

The [Modules](docs/modules.md) page describes what an application depends on.

### What a pull request needs

* Tests of the changed behaviour, passing on the database modules the change affects.
* The documentation in [docs](docs), the [README](README.md) and this guide updated to match, in the same pull
  request.
* `Closes #N` in the description when it resolves issue N.

## Building

Requires Java 25 and Maven 3.9 or later. The libraries target Java 25, the latest LTS release, so don't use language
features or APIs of later releases. A newer JDK is fine for building, as the compiler targets release 25. See [Java
version](docs/getting-started.md#java-version) for why.

The tests need a database. They run on SQL Server by default, which can be started with `bin/start-mssql.sh`. To run
them on PostgreSQL, start it with `bin/start-postgres.sh` and run the build with
`-Ddatabase=pgsql-jdbc -pl '!:hello-world-api,!:hello-world-backoffice,!:doc-diagrams'`, or with
`-Ddatabase=pgsql-r2dbc` or `-Ddatabase=pgsql-vertx` for its reactive drivers. The hello world demo runs on SQL Server
only, and its backoffice and the doc-diagrams module depend on it, so all three are left out. The tests of the core module that
need a database are run by the core-database-tests module, on the database `-Ddatabase` names. No module depends on
it, so the other modules don't wait for these tests, the longest of the build. Its test classes run at the same time,
the methods of a class one after the other, so a new test class of core that needs a database must not share tables or
other state with the others: give its schemas random names, as `Init.stateMachine` does.

The modules are built in parallel, one thread per CPU core, as `.mvn/maven.config` sets `-T 1C`. Add `-T 1` to build
them one after the other, e.g. to read the output of one module at a time.

A change seldom needs the whole build. To build and test only what it affects:

- `-pl :http-inbox -am` builds the module and the modules it depends on, and runs the tests of all of them. Add `-amd`
  to build and test the modules that depend on it too. The `:` selects the module by its artifact id, which, unlike its
  directory, doesn't change when the module moves in the tree.
- `-Dtest=HttpInboxTest -Dsurefire.failIfNoSpecifiedTests=false` runs only that test class, or
  `-Dtest='HttpInboxTest#whenRejected*'` some of its methods. The tests of the core module that need a database run in
  core-database-tests, so run them with e.g. `-pl :core-database-tests -am -Dtest=ConditionalTriggerTest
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

Where two dependencies ask for different versions of the same artifact, Maven takes the one nearest to the module,
which may be the older one. The build fails when that happens (the enforcer rule `requireUpperBoundDeps` in the parent
pom) and lists the paths to the artifact. Manage the newer version in `dependencyManagement` of the parent pom, or
import the BOM of the library it belongs to so that its artifacts stay at one version, with a comment that says why.

## Documentation

The documentation site is built with [Zensical](https://zensical.org) from the Markdown in [docs](docs), with diagrams
generated by the [doc-diagrams](modules/tools/doc-diagrams) module from the templates, the apps and the descriptors of the modules. To
preview it locally with live reload on http://localhost:8000:

```shell
bin/serve-docs.sh
```

This requires Graphviz (`dot`) and Python 3.10 or later in addition to the [build requirements](#building). Zensical is
installed into a `.venv` on first run. Set `PYTHON` to choose another interpreter, set `SKIP_DIAGRAMS=1` to reuse the
diagrams already generated in `docs/images`, or pass `--build` to do a strict build into `site` like CI does.

The Mermaid diagrams in the Markdown are drawn by the browser, and the diagrams in `docs/images` are SVG files. To
look at one where neither can be shown, e.g. in a coding agent's sandbox, render it to a PNG file in `target/diagrams`:

```shell
bin/render-diagram.sh docs/architecture.md        # every Mermaid diagram of a Markdown file, in Mermaid's own style
bin/render-diagram.sh docs/http-outbox.md 2       # only the second one
bin/render-diagram.sh --page architecture/        # as the site shows them, from the docs served by bin/serve-docs.sh
bin/render-diagram.sh docs/images/com.github.thxmasj.backend.diagram.state.Payment.svg  # a generated diagram
```

Add `--dark` to render a page or an SVG file in the dark colour scheme. The script reports the line and the error of a
Mermaid diagram that Mermaid can't parse. The script drives a headless Chromium with
[Playwright](https://playwright.dev/python/), which it installs into `.venv-playwright` on first run, except in the
agents' sandboxes, where the backend kit has installed it. On Linux, Chromium needs libraries that a minimal system may
not have: `sudo .venv-playwright/bin/playwright install-deps chromium` installs them. On arm64, Playwright itself needs
`libatomic1` first. Mermaid is loaded from unpkg.com,
as on the site.

## Making a release

A release publishes the libraries to [GitHub Packages](https://github.com/orgs/the-backend-project/packages?repo_name=backend),
where applications get them from (see [Adding the libraries](docs/getting-started.md#adding-the-libraries)). Someone who
can write to the repository makes it from `main`, once the build of `main` has passed, by creating a GitHub release
whose tag is the version, without a `v`:

```shell
gh release create 0.3.0 --repo the-backend-project/backend --target main --generate-notes
```

The workflow [Publish package to GitHub Packages](.github/workflows/maven-deploy.yml) then sets the version of every
pom to the tag with `versions:set`, builds without running the tests, which have passed on `main`, and deploys to the
repository `github` of the `distributionManagement` in the root pom, with the workflow's token. GitHub Packages doesn't
replace a version that has been published, so a failed or wrong release is made again under the next version, or after
deleting the package versions on GitHub.

A release publishes the libraries under `modules/libs`, the `templates`, and the poms they inherit from: `backend-parent`,
`backend-modules`, `backend-libs`, `backend-http` and `backend-database`. The aggregator poms of `modules/apps`,
`modules/tests` and `modules/tools` set `maven.deploy.skip`, which their modules inherit, so a module added below one of
them isn't published either. To see what a release would publish, without publishing it, run the steps of the workflow
on a copy of the repository, as `versions:set` changes the poms, with the artifacts deployed into a directory:

```shell
mvn -B versions:set -DnewVersion=0.3.0 -DgenerateBackupPoms=false
mvn -B deploy -DskipTests -Daether.artifactResolver.postProcessor.trustedChecksums.failIfMissing=false \
  -DaltDeploymentRepository=local::file:$PWD/target/staging
find target/staging -name '*.pom'
```

After the release, raise the version on `main` to the next snapshot in a pull request, with
`mvn versions:set -DnewVersion=0.4.0-SNAPSHOT -DgenerateBackupPoms=false`, which changes the versions of the modules
in their dependencies on each other too.

## Working on issues with a coding agent

The [fix](.agents/skills/fix/SKILL.md) skill takes a GitHub issue from the board to a pull request. It works with
[Claude Code](https://claude.com/claude-code) and [Mistral Vibe](https://github.com/mistralai/mistral-vibe), and needs
the [GitHub CLI](https://cli.github.com) (`gh`), logged in with your account. Run it with `/fix N` (or say "Fix #N"),
where N is the number of the issue, in a worktree of its own (see [Worktrees](#worktrees) below). It works on any
repository of the organization: it takes the repository from the remote of the checkout that points to
`the-backend-project`, or from the repository a fork was made from, and uses the organization's board. Steps that
need what only some repositories have, such as `backend`'s architecture rules, its docs site or its dependency updates
issue, it skips where the repository doesn't have them. The agent then:

1. Assigns the issue to you (the user `gh` is logged in as) and moves it to In Progress on the board. If someone else,
   such as another agent's account, is already assigned, it asks you first. Without write access to the repository it
   skips this step, and you work from a fork instead. In JetBrains Air, it also names its session
   `N - <issue title>`, so you can tell the sessions apart in Air's list of agent sessions, or tells you why it
   couldn't.
2. Names the worktree's branch `issue-N-<slug>` and bases it on `main`, if the branch has no commits or changes yet. If
   the issue was worked on before, in another worktree, on a branch or in a pull request, it shows you what it found and
   asks once whether to continue that work, start over or stop, since it may belong to another agent still working on
   the issue. To continue, it moves the earlier branch and its uncommitted changes into the worktree it runs in,
   removing the earlier worktree, and picks up what is left, review comments included. To start over, it begins again
   from `main` on a new branch and closes the earlier pull request once the new one is open.
3. Presents its plan. If the task is large or the plan is not obvious, it waits for you to confirm or correct the plan
   before starting the work; a trivial fix goes ahead right away.
4. Makes the change and runs the tests of the affected modules, checks it against the
   [architecture rules](docs/modules.md), asking you first if it can't keep to them, and
   updates `docs`, the README and this guide to match.
5. Merges or rebases what has landed on main, pushes the branch and opens a pull request that closes the issue.

The agent tells you the worktree's path when it presents its plan and again with the pull request, so you can open
it in your editor; `git worktree list` lists them all. The worktree stays in place for review changes. Remove it once
the pull request is merged.

### Worktrees

`/fix` works in a worktree that you create and start the agent in, in a directory outside the main checkout, such as
Air's `~/.air/worktrees`. [Worktrees](docs/coding-agents.md#worktrees) on the documentation site describes how to
create one, with JetBrains Air or with `git worktree`, and why the worktrees don't belong inside the main checkout.

### The agents' settings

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
agents in them, with IntelliJ's tools or access to the web, and what that lets an agent do. A sandbox mounts one
directory with the checkouts of all the organization's repositories and their worktrees, e.g.
`~/src/the-backend-project` with `backend` and `backend.worktrees` in it, and Air's worktree directory, so that the
agent can work on any of the repositories and clone the ones it creates where you see them. Everything in those
directories is visible to the agent, unpushed branches and untracked files included.

An agent's GitHub account is a member of the organization with Write on every repository, and its token is for all
of them, so that it can create repositories too: a classic token with `repo`, or a fine-grained one with the
organization as resource owner, "All repositories" and Administration write. The role, not the token, is what keeps the
agent from changing the rules of `main`. An agent that creates a repository is its admin until an owner takes it over,
so it tells you when it does; [Repositories the agents create](docs/coding-agents.md#repositories-the-agents-create)
describes the takeover.
