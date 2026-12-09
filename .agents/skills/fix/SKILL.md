---
name: fix
description: Start work on a GitHub issue. Use when the user says "Fix #N" (or invokes /fix N) — assigns the issue to the user and moves it to In Progress on the project board (if they have write access), names the branch of the worktree it was started in after the issue and bases it on main, asks for confirmation of the plan unless the task is trivial, brings the documentation in line with the change, syncs with main, and opens a PR when the fix is complete.
argument-hint: <issue-number>
---

Start work on the issue whose number the user gave, as in `/fix N` or "Fix #N". Below, N
stands for that number.

The repo is `the-backend-project/backend`; the board is
org project 1 ("The Backend"). The skill works for anyone who runs it with their own
`gh` login. Find out once what the user can do:

```sh
gh repo view the-backend-project/backend --json viewerPermission --jq .viewerPermission
git remote -v
```

- With `WRITE`, `MAINTAIN` or `ADMIN` the user can assign the issue, move it on the
  board and push branches to the repo. `<base>` below is the remote that points to
  `the-backend-project/backend` (usually `origin`), and branches are pushed there too.
- With less, the user works from a fork: skip steps 3 and 4 and say so. `<base>` is
  the remote that points to `the-backend-project/backend` (usually `upstream`; add it
  with `git remote add upstream https://github.com/the-backend-project/backend.git` if
  it is missing), and branches are pushed to the fork (usually `origin`).

1. **Check that you were started in a worktree.** The skill doesn't create
   worktrees: the user creates one, by hand or with the worktree option of
   JetBrains Air, and starts the agent in it. Compare the two directories git
   reports:

   ```sh
   git rev-parse --path-format=absolute --git-dir --git-common-dir
   ```

   If they are the same, you are in the main checkout. Stop there, without
   creating a branch or switching to one, and tell the user why a worktree is
   needed: the main checkout may hold their work in progress and is where other
   issues' worktrees come from, so switching its branch would disturb them, and
   each issue needs a directory of its own so that several can be worked on at
   the same time. Ask them to start you again in a worktree, created with Air's
   worktree option or by hand from the main checkout, in a directory outside it
   (see docs/coding-agents.md, "Worktrees"):

   ```sh
   git fetch <base>
   git worktree add --no-track -b issue-N-<slug> <worktree-dir>/issue-N-<slug> <base>/main
   ```

   Tell them too why the worktree belongs outside the main checkout, not in a
   directory inside it such as `.worktrees`:

   - IntelliJ's MCP tools send a call to the open project that contains the
     path. For a worktree inside the main checkout that is the main checkout, so
     they answer from `main`'s code without saying so; outside it they fail with
     a clear error instead.
   - Everything that walks the main checkout, such as `grep -r`, `find`, the
     IDE's index or `git status`, also sees every worktree's copy of the code,
     unless each tool is told to leave the directory out.
   - Git's own documentation (`git help worktree`) puts worktrees next to the
     main one in its examples, as in `git worktree add ../hotfix`, never inside
     it.

   If you are in a worktree, but its path is inside the main checkout (the
   parent of the `--git-common-dir` above), tell the user the same reasons and
   that they can move it with `git worktree move`, from the main checkout, once
   no agent works in it. Then go on there.

   Then look for a worktree or branch from an earlier start on the issue:

   ```sh
   git worktree list
   git branch --list 'issue-N-*'
   ```

   If the worktree you are in is on a branch for the issue, the user started you
   there to continue it: continue. A different worktree or branch for the issue
   may belong to another agent working on it right now. Never continue in it on
   your own: tell the user what you found (path, branch, last commit, uncommitted
   changes) and ask whether it is their earlier work. If they want to continue
   there, ask them to start you in that worktree. Otherwise leave it untouched.

2. **Read the issue:**
   `gh issue view N --json number,title,body,state,comments,assignees`.
   If it is closed, stop and tell the user. If anyone other than the user `gh` is
   logged in as (`gh api user --jq .login`) is assigned, such as another person or
   another agent's account, someone may already be working on it: stop and ask the
   user whether to go on before assigning it or moving it on the board.

   When running in JetBrains Air, name the session after the issue, so the user can
   tell it apart in Air's list of agent sessions: call Air's IDE tool
   `air_set_session_title` with the title `N - <issue title>`, shortened if the
   issue title is long. The agent may reach Air's IDE tools through a tool that runs
   them by name (e.g. `air_set_session_title --title '360 - Fix the timeout'`).
   If the call fails, or Air's tools are missing although you run in Air, as in a
   sandbox that keeps Air's `jetbrains_air_ide` server out, tell the user that the
   session wasn't named and why. Outside Air, skip this.

3. **Assign it** to the user `gh` is logged in as:
   `gh issue edit N --add-assignee @me`

4. **Move it to In Progress.** `item-add` is idempotent and returns the existing
   item if the issue is already on the board. It prints the item's id:

   ```sh
   gh project item-add 1 --owner the-backend-project \
     --url https://github.com/the-backend-project/backend/issues/N --format json --jq .id
   ```

   Then run a separate command that sets the item's Status, with the printed id in
   place of `<item-id>`:

   ```sh
   gh project item-edit --id <item-id> \
     --project-id PVT_kwDOCtCyDc4An_-_ \
     --field-id PVTSSF_lADOCtCyDc4An_-_zgfpLXU \
     --single-select-option-id 47fc9ee4
   ```

   Run these and the other commands of this skill as they are written: don't pass
   values between them through shell variables or command substitution (`$(...)`).
   Agents ask before running commands that use them, even ones the project's
   settings allow.

   Status option IDs: Todo `f75ad846`, In Progress `47fc9ee4`, Done `98236657`.
   These are the ids of the board, its Status field and the field's options. If the
   board is recreated, look them up with `gh project view 1 --owner
   the-backend-project --format json` and `gh project field-list 1 --owner
   the-backend-project --format json`. If the user can't write to the board, skip
   this step and say so.

5. **Put the worktree's branch on `<base>/main`, named after the issue.** The
   branch is `issue-N-<slug>`, where `<slug>` is the issue title lowercased,
   non-alphanumerics replaced by `-`, trimmed to a few words (e.g.
   `issue-136-timeout-rows-not-deleted`). Skip this step if the worktree is
   already on a branch for the issue (step 1).

   A worktree created with Air is on a branch Air named, starting from whatever
   the main checkout had. If that branch has no commits of its own
   (`git log <base>/main..HEAD` prints nothing) and `git status` shows no
   changes, rename it and bring it up to date:

   ```sh
   git fetch <base>
   git branch -m issue-N-<slug>
   git rebase <base>/main
   ```

   If it has commits or changes, they may be the user's: ask before going on. If
   a branch `issue-N-<slug>` already exists and the user did not say it is
   theirs (step 1), choose a different slug instead of reusing it.

   Do all the remaining steps in this worktree: edit files under its path and
   run git, Maven and the docs build there.

   Don't rely on IntelliJ's MCP tools (`intellij`) for the code in the worktree.
   They only work on projects open in the IDE, and nothing opens a worktree as a
   project of its own, Air's worktree sessions included: for a worktree inside
   the main checkout they quietly answer from the main checkout, and for one
   outside it they fail. Read and search the worktree's files with the agent's
   own tools instead.

6. **Plan, and confirm the plan if it needs it.** Tell the user the branch name
   and the absolute path of the worktree, on a line of their own before any
   question, so they can open it in their editor. Then give your plan: what
   you will change, where, and how you will test it. Then decide whether the
   plan needs confirmation before you spend effort on it:

   - **Ask first** when the task is large or the plan is not obvious: it touches
     several modules or public API, changes the database schema or behaviour users
     rely on, involves a design choice the issue leaves open, or the issue can be
     read more than one way. Stop and ask the user to confirm or correct the plan
     (with the agent's tool for asking the user questions when the choice is between
     concrete alternatives), and don't start the work until they answer.
   - **Proceed** when the task is trivial and the plan is obvious from the issue,
     for example a small, local fix with one reasonable solution. Say that you are
     going ahead without confirmation.

   If the work turns out to be bigger or different than planned, stop and confirm
   the new plan before continuing.

   An issue labelled `dependencies` lists newer versions of dependencies and
   plugins, found daily by the Dependency updates workflow. Look for updates again
   with the versions plugin (see `AGENTS.md`), since the list may be out of date,
   and plan to update them all, except those the issue says are ignored. Raising
   a dependency or plugin to a new major version, or one that needs code changes,
   needs confirmation; the rest doesn't. An update the user decides not to make
   now goes into `IGNORED` in `.github/workflows/dependency-updates.yml`, with the
   reason, in the same pull request, so the next issue doesn't list it again.
   Record the checksums and sort the checksums file as `AGENTS.md` describes, and
   run the tests of every module.

7. **Check the change against the architecture rules.** Before committing the
   change, stage the files it adds or changes (`git add <paths>`), so that new
   files are in the diff too, and check with `git status` that no scratch files,
   logs or local configuration are staged with them. Find where the branch left
   main with `git merge-base HEAD <base>/main`, and read
   the diff from there (`git diff --cached <merge-base>`), with the printed
   commit in place of `<merge-base>`. A diff against `<base>/main` itself would
   also show what landed on main since, reversed, as a fetch in any worktree
   moves it. Read the diff against the rules in `docs/modules.md`, which
   `AGENTS.md` points to:

   - Does a layer speak of the concepts of the layer below, such as tables, SQL,
     keys, drivers or HTTP clients in the state machine? Look for names leaking as
     strings too, such as a table name in an exception or a message, which no
     tool catches.
   - Does a method return a helper's working types for its callers to take apart,
     or a facade pass them on?
   - Is anything more visible than its users need: a `public` member of a
     package-private class, a `public` method nothing outside the package calls,
     or a class nothing extends that isn't `final`?
   - Does the change add a dependency cycle between modules, packages or classes,
     such as a helper returning a type nested in the class that uses it?
   - Does a `module-info.java` export more, or to more modules, than before?

   Design what breaks a rule differently. If that isn't possible, don't commit
   it: tell the user what leaks and why, and ask how to go on.

8. **Make the documentation match the change.** Before pushing, check that the
   documentation describes what the branch does now:

   - Look up what the change touches (`git diff <merge-base> --stat`, with the
     merge base found again as in step 7, since merging main moves it) and grep
     `docs/*.md`, `README.md`, `CONTRIBUTING.md`, `AGENTS.md` and the Javadoc of the touched public types for the
     classes, methods, configuration, endpoints, tables and behaviour involved.
   - Fix whatever the change made wrong or out of date, including code samples,
     names and defaults that were renamed or removed. Document new behaviour that
     users of the library need to know about, on the page that already covers that
     area. A new page also needs an entry in `nav` in `zensical.toml`.
   - If the docs changed, do a strict build like CI with `/serve-docs --build` and
     fix any warnings.

   Commit the documentation together with the change it describes. In the PR
   description, name the pages that were updated, or say why no documentation
   needed to change.

9. **Sync with main before every push.** Before pushing the branch, whether to open
   the PR or to update it, bring in what has landed on main since:

   ```sh
   git fetch <base>
   git rebase <base>/main   # branch not pushed yet
   git merge <base>/main    # branch already pushed: no force push
   ```

   If main moved, resolve any conflicts and run the tests of the affected modules
   again before pushing.

10. **Open a PR when the fix is complete.** Once the issue is resolved, the tests of
    the affected modules pass and the documentation is up to date, commit, sync with
    main (step 9), push the branch and open the PR without waiting to be asked:

    ```sh
    git push -u origin issue-N-<slug>
    gh pr create --repo the-backend-project/backend --title "<what the change does>" --body-file - <<'EOF'
    Closes #N. ...
    EOF
    ```

    Pass the description with `--body-file` and a quoted heredoc as above, never
    with `--body`: inside double quotes the shell runs whatever is in backticks,
    so Markdown code spans in the description would run as commands and drop out
    of the text (see `AGENTS.md`).

    When working from a fork, push to the fork's remote and add
    `--head <fork-owner>:issue-N-<slug>` to `gh pr create`.

    Include `Closes #N` in the body so that merging closes the issue. Tell the user
    the PR's URL and the absolute path of the worktree, since this is the
    message they read at the end. If the fix is not complete, for example
    because a question is still open or tests fail, don't open a PR. Tell the
    user what is left instead.

    Leave the worktree in place after opening the PR, since review changes are
    made there. Removing it is up to the user once the PR is merged, in Air or
    from the main checkout with `git worktree remove <path>` and
    `git branch -D issue-N-<slug>`.
