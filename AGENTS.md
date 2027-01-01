# Conventions for coding agents

This file holds the conventions every contributor's coding agent follows in this repository. Mistral Vibe reads it
directly, and Claude Code reads it through [CLAUDE.md](CLAUDE.md). The sections up to the shared conventions are this
repository's own; the shared ones at the end, and the `/fix` skill, are copied from
[the-backend-project/agents](https://github.com/the-backend-project/agents). Building, testing and the rest of the
contributor workflow are described in [CONTRIBUTING.md](CONTRIBUTING.md); read it before building or testing. Keep personal setup out of this file, such as the
GitHub account an agent uses, how tools get on the PATH, or Podman instead of Docker. It belongs in the agent's
user-level instructions or memory.

## Building and testing

- The libraries target Java 25, the latest LTS release (see [Java version](docs/getting-started.md#java-version)). A newer local
  JDK is fine for building, because the compiler targets release 25, but don't use language features or APIs newer than
  Java 25.
- Run the tests of the modules a change affects before opening a pull request. They need a database: SQL Server
  (`bin/start-mssql.sh`, port 11433) by default, or PostgreSQL (`bin/start-postgres.sh`, port 15432) with
  `-Ddatabase=pgsql-jdbc`, `pgsql-r2dbc` or `pgsql-vertx` and
  `-pl '!:hello-world-api,!:hello-world-backoffice,!:hello-world-mcp,!:doc-diagrams'`. Check whether the port already answers before
  starting a database. In a Docker sandbox, where `HTTPS_PROXY` points to `gateway.docker.internal`, the databases run
  in the sandbox's own Docker (see [Working with coding agents](docs/coding-agents.md#the-test-databases)): start
  them there with the scripts. If SQL Server exits at once, the sandbox wasn't created with 4K pages: test with
  PostgreSQL and tell the user. The tests of the core module that need a database are run by
  core-database-tests, in parallel.
- After adding or upgrading a dependency or plugin, record the checksums as described in
  [Dependency checksums](CONTRIBUTING.md#dependency-checksums), with the Maven version CI uses as well as the local one
  if they differ. Different Maven versions write `.mvn/checksums/checksums.sha256` in different orders, so sort it with
  `LC_ALL=C sort` afterwards to keep the diff to the added lines.
- Find newer versions of the dependencies and plugins with the versions plugin, which runs without asking like every
  `mvn` command, instead of looking them up with `curl` or parsing the poms with scripts:
  `mvn versions:display-dependency-updates versions:display-plugin-updates -DprocessDependencyManagementTransitive=false`.

## Architecture

- Follow the rules in [Modules](docs/modules.md): each layer speaks its own concepts and doesn't leak those of the
  layer below, a method answers in its callers' concepts rather than returning its helpers' working types, everything
  is as private as its users allow, and there are no dependency cycles.
- Design a change that would break one of them differently. If that isn't possible, raise it with the user before
  committing the change, with what leaks and why.
- Review new or wider exports in a `module-info.java` as changes to an abstraction. Keep the ArchUnit rules in
  `ArchitectureTest` passing, and don't weaken them to let a change through.

## Code

- Don't put `--` comments inside SQL strings or text blocks. The SQL is sent to the database as written, comments
  included. Explain the SQL with Java comments outside the string instead.

## Documentation

- Keep [docs](docs), the [README](README.md) and [CONTRIBUTING.md](CONTRIBUTING.md) in line with the change, in the same
  pull request. A new page in `docs` also needs an entry in `nav` in `zensical.toml`.
- When `docs` changed, do a strict build like CI with `bin/serve-docs.sh --build` and fix any warnings. The skill
  `/serve-docs` serves the documentation with live reload, or does the strict build with `--build`. An agent that can't
  run commands in the background, such as Mistral Vibe, only does the build.
- Look at a new or changed diagram before asking the user to review it, by rendering it to a PNG with
  `bin/render-diagram.sh` and viewing the PNG it prints the path of. Look at it in the light and the dark colour
  scheme, where you can:
    - A Mermaid diagram in the Markdown: `bin/render-diagram.sh --page <path> [index]`, and again with `--dark`, while
      `bin/serve-docs.sh` serves the docs, shows it with the site's theme in either scheme. Without the server,
      `bin/render-diagram.sh <file.md> [index]` shows it in Mermaid's default style, in the light scheme only (`--dark`
      doesn't apply to Markdown files), so tell the user that the dark scheme wasn't checked.
    - A diagram that `doc-diagrams` generates with Graphviz into `docs/images`, e.g. after changing the diagram module,
      a DOT file in the resources of `doc-diagrams` or an entity type the docs show: generate it again with
      `bin/serve-docs.sh --build`, then `bin/render-diagram.sh docs/images/<name>.svg`, and again with `--dark`.

  If you can't view images, tell the user the paths instead. Check that every label is legible, nothing is cut off or
  overlaps, and the outlines and arrows are visible against the background.

<!-- BEGIN shared conventions: copied from the-backend-project/agents, change them there -->
## Git and GitHub

- Work on an issue in a worktree of its own, outside the main checkout, never by switching branches in the main
  checkout. The user creates the worktree, by hand or with an editor, and starts the agent in it. The branch is
  named `issue-N-<slug>` after the issue.
- Don't rely on IntelliJ's MCP tools for code in a worktree: they only work on projects open in the IDE, which a
  worktree isn't, and answer from the main checkout or fail.
- Rebase onto `main` before the first push, and merge `main` into the branch after that. Don't force-push a branch that
  has been pushed.
- Don't add `Co-Authored-By` trailers for coding agents to commit messages.
- Title a pull request as a [Conventional Commit](https://www.conventionalcommits.org/en/v1.0.0/), such as
  `feat: Add a page` or `fix(api)!: Change a response`, as it is squash-merged with its title as the commit's title.
  `!` after the type or scope marks a breaking change, which the release takes its version from. In an app, merging a
  `feat`, `fix`, `perf` or `revert` releases and deploys it, and other types don't (see
  [Deploying each merged pull request](https://github.com/the-backend-project/agents#deploying-each-merged-pull-request)).
- The description of a pull request becomes the body of its commit on `main`, which the release takes its notes from
  (see [Releasing](https://github.com/the-backend-project/agents#releasing)). Lay it out in this order:
  1. What changed and why, for someone who uses the library or the app, with no heading: the text of the notes.
  2. `## How to adapt`, for a breaking change: what a repository that uses it has to change.
  3. What only a reviewer needs, such as which documentation was updated, or why none needed to change, under
     `## Review`. The notes leave out every heading but `## How to adapt`.
  4. `Closes #N`, for a pull request that resolves issue N, and other trailers, which the notes leave out too.

  Make the description final before turning on auto-merge, as the commit may get the description of that moment.
- When you create a repository in the organization, tell the user, so that an owner can take it over: until then you
  are its admin, and it has no rules for `main` (see
  [Repositories the agents create](https://github.com/the-backend-project/agents#repositories-the-agents-create)).
  Clone it next to the main checkout of this repository, in the directory the sandbox mounts.
- Add issues you create to the [project board](https://github.com/orgs/the-backend-project/projects/1), as Todo, if you
  have access to it.
- Pass the text of an issue, pull request or comment to `gh` with `--body-file`, from a file or from a quoted heredoc
  (`--body-file - <<'EOF'`), never with `--body`. Inside double quotes the shell runs whatever is in backticks, so
  Markdown code spans would be executed as commands and dropped from the text.
- Write a bare `@name` in issues, pull requests and comments only to notify that user. Put code and placeholders such as
  `@me` in backticks.

## Skills

The skills are in `.agents/skills`, which Claude Code finds through the symbolic link `.claude/skills`. Keep them free
of features only one agent has, such as argument placeholders or tool names. A tool that the environment gives every
agent, such as a tool of the editor the agents run in, may be named, if the skill also says what to do where the tool
is missing.

- `/fix N` takes issue N from the board to a pull request, following the conventions above. See
  [The `/fix` skill](https://github.com/the-backend-project/agents#the-fix-skill).
- `/fix` marks a pull request breaking, with `!` in its title and a section `## How to adapt`, when a repository that
  uses the library or the app has to change to take it, since the release chooses its version by the commits.
- `/release [V]` starts the repository's workflow Release, which releases the library to GitHub Packages, as version V
  or the one the commits since the last release call for, and opens a pull request in each repository that uses it,
  which raises the version and records the checksums. The workflow also runs on a schedule. The poms on `main` keep
  the version `0-SNAPSHOT`, which a release doesn't change. See
  [Releasing](https://github.com/the-backend-project/agents#releasing) and
  [The `/release` skill](https://github.com/the-backend-project/agents#the-release-skill).
- `/fix`, `/release` and this part of `AGENTS.md` are copied from
  [the-backend-project/agents](https://github.com/the-backend-project/agents), and a check fails when a copy differs.
  Change them there, not in a copy.
<!-- END shared conventions -->
