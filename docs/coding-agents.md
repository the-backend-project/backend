# Working with coding agents

A coding agent, such as Claude Code or Mistral Vibe, does the work of an issue from start to end: it reads the issue,
plans the change, writes the code and the documentation, runs the tests and opens a pull request. You decide what to
work on, confirm the plan when it isn't obvious, and review the pull request. Several agents can work at the same time,
each on its own issue.

What the agents need in every repository of the organization is in its own repository,
[the-backend-project/agents](https://github.com/the-backend-project/agents), whose README describes it:

- The [`/fix` skill](https://github.com/the-backend-project/agents#the-fix-skill), which takes an issue from the
  [project board](https://github.com/orgs/the-backend-project/projects/1) to a pull request, and the
  [worktrees](https://github.com/the-backend-project/agents#worktrees) the agents work in.
- The conventions that the agents follow in every repository, such as those for Git and GitHub.
- Running the agents in a [Docker Sandbox](https://github.com/the-backend-project/agents#sandboxing), with its
  base kit and the kits you add when you want them: an editor over ACP, IntelliJ's tools or the web.

This page describes what `backend` adds to that: its conventions, its kit with the Java toolchain and the test
databases.

## Conventions

The agents follow the project's conventions in
[AGENTS.md](https://github.com/the-backend-project/backend/blob/main/AGENTS.md), as human contributors do. Its sections
on building, testing, architecture, code and documentation are `backend`'s own. The part between the
`BEGIN shared conventions` and `END shared conventions` markers, with the Git and GitHub conventions, and the `/fix`
skill in `.agents/skills` are copies of those in `agents`, which the workflow `check-shared-files` compares with
`agents` in every pull request (see
[Shared conventions and skills](https://github.com/the-backend-project/agents#shared-conventions-and-skills)). Change
them in `agents`, then copy them here. The skill `/serve-docs` is `backend`'s own.

## The Java kit

The kit in [.agents/sandbox/java](https://github.com/the-backend-project/backend/tree/main/.agents/sandbox/java) adds
the JDK and Maven to the agent's image, Graphviz, and the headless Chromium of
[Playwright](https://playwright.dev/python/) in `/opt/playwright`, with which `bin/render-diagram.sh` renders the
diagrams of the docs, Mermaid and Graphviz, to PNG files for the agent to look at. It imports the CA of the sandbox's
proxy into Java's trust store, and allows the hosts that building and testing `backend` needs: Maven Central, PyPI (for
the docs), unpkg.com (for Mermaid, which the docs load from there) and the test databases on the host. While the sandbox
is installed, it allows PyPI and Playwright's CDN as well. It goes with the base kit of `agents`, which allows GitHub
and the package sources that its install hooks use. Other Java repositories of the organization can use it too.

Where the steps differ between the agents, they are in a tab for each. Choosing a tab chooses that agent in every
tab on the page.

## Initial setup

Besides the [initial setup](https://github.com/the-backend-project/agents#initial-setup) of `agents`, start the test
databases on the host with `bin/start-mssql.sh` and `bin/start-postgres.sh`, with Docker or Podman. They run on the
host, not in the sandbox, because SQL Server can't run in the sandbox on Apple silicon. A script run again asks before
it replaces the database it started earlier. The Java kit forwards ports 11433 and 15432 in the sandbox to the same
ports on the host's `127.0.0.1`, so nothing else on the host may listen on them there, such as the port forwarding of
another container runtime.

## Creating the sandbox

Create the sandbox with the base kit and the Java kit, as
[Creating the sandbox](https://github.com/the-backend-project/agents#creating-the-sandbox) in `agents` describes, which
also says what the sandbox mounts and how to add an editor's ACP server, IntelliJ's tools or the web. For the agents'
terminal UIs:

```shell
repos=~/repos              # the main checkouts and their worktrees
base='git+https://github.com/the-backend-project/agents.git#ref=main&dir=kits/base'
java='git+https://github.com/the-backend-project/backend.git#ref=main&dir=.agents/sandbox/java'
mkdir -p "$repos"
```

=== "Claude Code"

    ```shell
    sbx create --name backend-claude --kit "$base" --kit "$java" claude "$repos"
    ```

=== "Mistral Vibe"

    ```shell
    sbx create --name backend-vibe --kit "$base" --kit "$java" sbx/vibe "$repos"
    ```

Then [set it up](https://github.com/the-backend-project/agents#setting-up-the-sandboxes), with the agent's GitHub token,
access to its model and its git user. `sbx rm` also removes the Maven repository that the sandbox keeps in its own
`~/.m2`, so a sandbox created again starts with an empty one.

## What the Java kit opens

`mvn deploy` fails in the sandbox, as the sandbox can't reach where the artifacts are deployed. Besides the ways from
the sandbox to the host that
[Letting the sandbox reach the web](https://github.com/the-backend-project/agents#letting-the-sandbox-reach-the-web)
describes, the Java kit opens these:

- The agent can change what the host runs from the checkout: the scripts in `bin`, the files in `test` that set up the
  test databases, and the settings in `.mvn`. Read an agent's changes before you run anything from its branch.
- The test databases run on the host, and the kit allows their ports. A superuser could reach out of the database's
  container, e.g. with `COPY ... TO PROGRAM` in PostgreSQL, or with streaming jobs in Azure SQL Edge, and the container
  reaches every port of the host's `localhost` through the container runtime, past the sandbox's network policy. So the
  tests log in as `testadmin` and `testlogin`, which may only create schemas and tables in the `work` database or use
  them, and `bin/start-mssql.sh` and `bin/start-postgres.sh` give `sa` and `postgres` a random password, used to set up
  the database and kept only in the container's configuration on the host. This holds only while the scripts in `bin`
  and the files in `test` are as on `main`: changed, they could give the tests' logins more rights. The scripts show
  such changes and ask before they start a database, but an agent could change that check too, so read the changes.
