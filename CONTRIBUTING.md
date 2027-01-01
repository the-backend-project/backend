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
| [modules/libs/transport](modules/libs/transport)                            | The inbox and the outbox, independent of the transport their messages are received and sent with (`transport-inbox`, `transport-outbox`) |
| [modules/libs/http](modules/libs/http)                                      | HTTP messages shared by the inbox and the outbox (`http`, in `common`), and receiving and sending HTTP requests as entities, with the HTTP server and the clients (`http-inbox`, `http-outbox`) |
| [modules/libs/backoffice](modules/libs/backoffice)                          | The web application for looking into the entities of an application              |
| [modules/libs/mcp](modules/libs/mcp)                                        | The MCP server serving the requests of an application's API as tools to agents   |
| [modules/libs/test-api](modules/libs/test-api)                              | The API for tests to look into and manipulate the database of a state machine    |
| [modules/libs/diagram](modules/libs/diagram)                                | State, ER and sequence diagrams of entity types, bounded contexts and event logs |
| [modules/templates](modules/templates)                                      | Ready-made models of a domain, such as card payments                             |
| [modules/tests/core-database](modules/tests/core-database)                  | `core-database-tests`: runs the tests of core that need a database, on the database of `-Ddatabase` |
| [modules/apps](modules/apps)                                                | The hello world demo, with its domain and a module per process, the API, the backoffice and the MCP server, compiled to native executables |
| [modules/tools/doc-diagrams](modules/tools/doc-diagrams)                    | Generates the diagrams of the documentation, from the templates, the apps and the modules |
| [docs](docs)                                                                | The documentation site, see [Documentation](#documentation)                      |
| [bin](bin), [test](test)                                                    | Scripts to start the test databases, and their setup, copied from [agents](https://github.com/the-backend-project/agents), and to serve the docs |
| [.agents](.agents)                                                          | The skills of the coding agents, with `/fix` copied from [agents](https://github.com/the-backend-project/agents) |
| [.mvn/checksums](.mvn/checksums)                                            | The pinned checksums of all dependencies, see [below](#dependency-checksums)     |

The [Modules](docs/modules.md) page describes what an application depends on. The deployment of the apps to Azure
Functions is in [deploy-azure](https://github.com/the-backend-project/deploy-azure), a repository of its own, which
relies on the conventions in [Deploying the applications](docs/deployment.md): a change to them needs a change there
too.

### What a pull request needs

* Tests of the changed behaviour, passing on the database modules the change affects.
* The documentation in [docs](docs), the [README](README.md) and this guide updated to match, in the same pull
  request.
* `Closes #N` in the description when it resolves issue N.

## Building

Requires Java 25 and Maven 3.9 or later. The libraries target Java 25, the latest LTS release, so don't use language
features or APIs of later releases. A newer JDK is fine for building, as the compiler targets release 25. See [Java
version](docs/getting-started.md#java-version) for why.

The tests need a database. They run on SQL Server by default, which can be started with `bin/start-mssql.sh`. It runs
Microsoft's Azure SQL Database container, in preview, which is built for amd64 and arm64, so it runs without emulation
on a Mac with Apple silicon too. It needs at least 2 GB of memory in the container runtime's virtual machine. Like Azure
SQL Database, it can't switch to another database with `USE`, so a script that sets up a database runs connected to it,
as `test/mssql/init-database.sql` does.

To run the tests on PostgreSQL, start it with `bin/start-postgres.sh` and run the build with
`-Ddatabase=pgsql-jdbc -pl '!:hello-world-api,!:hello-world-backoffice,!:hello-world-mcp,!:doc-diagrams'`, or with
`-Ddatabase=pgsql-r2dbc` or `-Ddatabase=pgsql-vertx` for its reactive drivers. The hello world demo runs on SQL Server
only, and its backoffice, its MCP server and the doc-diagrams module depend on it, so all four are left out. The tests of the core module that
need a database are run by the core-database-tests module, on the database `-Ddatabase` names. No module depends on
it, so the other modules don't wait for these tests, the longest of the build. Its test classes run at the same time,
the methods of a class one after the other, so a new test class of core that needs a database must not share tables or
other state with the others: give its schemas random names, as `Init.stateMachine` does.

The scripts that start the test databases, and the files in `test` that set them up, are copies of the
[shared files](https://github.com/the-backend-project/agents#shared-conventions-and-skills) of `agents`, which
`check-shared-files` compares with `agents` in every pull request: change them there. The scripts are the only place
the images of the databases are pinned, by digest, so a new digest takes a pull request in `agents`, whose sync brings
it here, and the cache of the images in a coding agent's sandbox follows it (see
[The cache of the test databases' images](https://github.com/the-backend-project/agents#the-cache-of-the-test-databases-images)).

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
bin/render-diagram.sh docs/outbox.md 2       # only the second one
bin/render-diagram.sh --page architecture/        # as the site shows them, from the docs served by bin/serve-docs.sh
bin/render-diagram.sh docs/images/com.github.thxmasj.backend.diagram.state.Payment.svg  # a generated diagram
```

Add `--dark` to render a page or an SVG file in the dark colour scheme. The script reports the line and the error of a
Mermaid diagram that Mermaid can't parse. The script drives a headless Chromium with
[Playwright](https://playwright.dev/python/), which it installs into `.venv-playwright` on first run, except in the
agents' sandboxes, where the Java kit has installed it. On Linux, Chromium needs libraries that a minimal system may
not have: `sudo .venv-playwright/bin/playwright install-deps chromium` installs them. On arm64, Playwright itself needs
`libatomic1` first. Mermaid is loaded from unpkg.com,
as on the site.

## Making a release

A release publishes the libraries to [GitHub Packages](https://github.com/orgs/the-backend-project/packages?repo_name=backend),
where applications get them from (see [Adding the libraries](docs/getting-started.md#adding-the-libraries)), and the
images of the apps to ghcr.io. The workflow [Release](.github/workflows/release.yml) makes it, with the shared
workflow of [the-backend-project/agents](https://github.com/the-backend-project/agents#releasing): every Monday, if a
pull request was merged since the last release, or when someone who can write to the repository starts it, from the
Actions tab, with `/release`, or with:

```shell
gh workflow run release.yml --repo the-backend-project/backend -f dry-run=true
gh workflow run release.yml --repo the-backend-project/backend
```

The first only shows what would be released. The workflow releases the last commit of `main`, once its build has
passed, as a GitHub release whose tag is the version, without a `v`. Below 1.0.0 the version is the next minor version
if one of the pull requests since the last release has the label `breaking`, and the next patch version otherwise; the
input `version` overrides it. A pull request is labelled `breaking`, with a section `## How to adapt` in its
description, when an application or another repository of the organization has to change to take it, such as for a
public type renamed or a [convention](docs/deployment.md#changing-the-conventions) changed. The notes list those pull
requests first, and the workflow opens an issue in each repository of the organization whose poms use the libraries,
with what to raise and how to adapt.

The workflow [Publish package to GitHub Packages](.github/workflows/maven-deploy.yml), which the release starts, then
sets the version of every
pom to the tag with `versions:set`, builds without running the tests, which have passed on `main`, and deploys to the
repository `github` of the `distributionManagement` in the root pom, with the workflow's token. GitHub Packages doesn't
replace a version that has been published, so a failed or wrong release is made again under the next version, or after
deleting the package versions on GitHub.

Once the libraries are published, the same workflow builds the image of each process of the apps and pushes it to
ghcr.io (see [The images of a release](docs/deployment.md#the-images-of-a-release)), one job per image, and lists the
digests of the images in the summary of its run. The release already has its libraries when an image fails to build,
so re-run the failed jobs of the run, which build and push only their images. A package on ghcr.io is private when it is
first pushed, and the workflow's token can't change that, so after the first release that pushes an image, an owner of
the organization makes its package public, under Package settings, Danger Zone, Change visibility.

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

The poms on `main` keep the version `0-SNAPSHOT`, which never changes: the version of a release comes from its
tag only, so `main` isn't raised to a next snapshot after a release. The version starts with a digit, as `javac`, to
which the compiler plugin passes it as the version of each module, rejects one that doesn't.

## Working on issues with a coding agent

The [fix](.agents/skills/fix/SKILL.md) skill takes a GitHub issue from the board to a pull request. It works with
[Claude Code](https://claude.com/claude-code) and [Mistral Vibe](https://github.com/mistralai/mistral-vibe), and needs
the [GitHub CLI](https://cli.github.com) (`gh`), logged in with your account. Run it with `/fix N` (or say "Fix #N"),
where N is the number of the issue, in a worktree of its own outside the main checkout. The skill, and what the agents
need in every repository of the organization, are in
[the-backend-project/agents](https://github.com/the-backend-project/agents), whose README describes
[the steps of `/fix`](https://github.com/the-backend-project/agents#the-fix-skill),
[the worktrees](https://github.com/the-backend-project/agents#worktrees) and
[running the agents in a sandbox](https://github.com/the-backend-project/agents#sandboxing). This repository has a
copy of the skill and of the shared conventions at the end of [AGENTS.md](AGENTS.md), which the workflow
`check-shared-files` compares with `agents`: change them there, then copy them here with
`bin/sync-shared-files.sh` of `agents`.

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
matches commands by their beginning only. To limit what an agent can do, run it in a Docker Sandbox, as the
[README of agents](https://github.com/the-backend-project/agents#sandboxing) describes, with the base kit of `agents`
and its [Java kit](https://github.com/the-backend-project/agents#the-java-kit), which adds the JDK, Maven and what
building and testing this repository needs. [Working with coding agents](docs/coding-agents.md) on the documentation
site describes how to create the sandbox, the test databases the agent runs in it, and what the kit lets an agent do.
