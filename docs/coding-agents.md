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
  base kit and the kits you add when you want them: an editor over ACP, IntelliJ's tools or the web. The kit
  [github-packages](https://github.com/the-backend-project/agents#reading-from-github-packages) is for the repositories
  that build on `backend`'s libraries, such as `transport-kafka`: it lets Maven in the sandbox read them from GitHub
  Packages. `backend` itself doesn't need it.

This page describes what `backend` adds to that: its conventions, the test databases and what the Java kit of `agents`
opens for them.

## Conventions

The agents follow the project's conventions in
[AGENTS.md](https://github.com/the-backend-project/backend/blob/main/AGENTS.md), as human contributors do. Its sections
on building, testing, architecture, code and documentation are `backend`'s own. The part between the
`BEGIN shared conventions` and `END shared conventions` markers, with the Git and GitHub conventions, the `/fix`
skill in `.agents/skills`, and the scripts that start the test databases with the files in `test` that set them up are
copies of those in `agents`, which the workflow `check-shared-files` compares with
`agents` in every pull request (see
[Shared conventions and skills](https://github.com/the-backend-project/agents#shared-conventions-and-skills)). Change
them in `agents`, then copy them here. The skill `/serve-docs` is `backend`'s own.

## The Java kit

The sandbox gets the JDK, Maven and the rest of what building and testing `backend` and checking its docs need from
[the Java kit](https://github.com/the-backend-project/agents#the-java-kit) of `agents`, which also installs the
headless Chromium with which `bin/render-diagram.sh` renders the diagrams of the docs. It goes with the base kit of
`agents`.

Where the steps differ between the agents, they are in a tab for each. Choosing a tab chooses that agent in every
tab on the page.

## Creating the sandbox

Do the [initial setup](https://github.com/the-backend-project/agents#initial-setup) of `agents` first. Then create the
sandbox with the base kit and the Java kit, as
[Creating the sandbox](https://github.com/the-backend-project/agents#creating-the-sandbox) in `agents` describes, which
also says what the sandbox mounts and how to add an editor's ACP server, IntelliJ's tools or the web. Add
`--page-size 4k`, which needs sbx 0.55 or later: SQL Server's container doesn't start with the 16K memory pages that a
sandbox on Apple silicon has otherwise (see [The test databases](#the-test-databases)). The page size is chosen when
the sandbox is created, so a sandbox created without it has to be created again. For the agents' terminal UIs:

```shell
repos=~/repos              # the main checkouts and their worktrees
base='git+https://github.com/the-backend-project/agents.git#ref=main&dir=docker-sbx/base'
java='git+https://github.com/the-backend-project/agents.git#ref=main&dir=docker-sbx/java'
mkdir -p "$repos"
```

=== "Claude Code"

    ```shell
    sbx create --name backend-claude --page-size 4k --kit "$base" --kit "$java" claude "$repos"
    ```

=== "Mistral Vibe"

    ```shell
    sbx create --name backend-vibe --page-size 4k --kit "$base" --kit "$java" sbx/vibe "$repos"
    ```

Then [set it up](https://github.com/the-backend-project/agents#setting-up-the-sandboxes), with the agent's GitHub token,
access to its model and its git user. `sbx rm` also removes the Maven repository that the sandbox keeps in its own
`~/.m2`, so a sandbox created again starts with an empty one.

## The test databases

The agent starts the test databases itself, in the sandbox's own Docker, with `bin/start-mssql.sh` and
`bin/start-postgres.sh`, as on a developer's machine. They publish ports 11433 and 15432 on the sandbox's `localhost`,
where the tests connect to them, and nothing runs on the host for them.

The Java kit keeps the images of the databases in a cache, a volume that outlives the sandbox, so that a recreated
sandbox loads them from there in seconds, rather than pulling them through the sandbox's proxy, which takes the better
part of an hour for SQL Server's. A hook fills the cache in the background when the sandbox starts, so a database
started in a new sandbox before the hook is done may still pull its image.
[The cache of the test databases' images](https://github.com/the-backend-project/agents#the-cache-of-the-test-databases-images)
in `agents` describes the hook and its log, and how to list and remove the volume, which is kept when the sandbox is
removed. The hook takes the images from the scripts on `main` of `agents`, of which the scripts here are copies, so a
new digest reaches the cache at the next start once it is on `main` there.

The images share the sandbox's Docker disk, which is under 10 GB, with the images and build cache of everything else
the agent runs there. When it runs full, `docker system prune -a` in the sandbox removes every image that no container
uses, the databases' too once their containers are gone, which the next start of the sandbox loads from the cache again.

## What the Java kit opens

`mvn deploy` fails in the sandbox, as the sandbox can't reach where the artifacts are deployed. Besides the ways from
the sandbox to the host that
[Letting the sandbox reach the web](https://github.com/the-backend-project/agents#letting-the-sandbox-reach-the-web)
describes, the Java kit opens these:

- The agent can change what the host runs from the checkout: the scripts in `bin`, the files in `test` that set up the
  test databases, and the settings in `.mvn`. Read an agent's changes before you run anything from its branch.
- The kit allows the registries of the test databases' images, so an agent can pull any image from them and run it in
  the sandbox's Docker. The test databases run there too: a superuser who reaches out of a database's container, e.g.
  with `COPY ... TO PROGRAM` in PostgreSQL, or with an external data source in SQL Server, is in the sandbox, behind its
  network policy, not on the host. The tests still log in as `testadmin` and `testlogin`, which may only create schemas
  and tables in the `work` database or use them, and `bin/start-mssql.sh` and `bin/start-postgres.sh` give `sa` and
  `postgres` a random password, as they do on a developer's machine.
