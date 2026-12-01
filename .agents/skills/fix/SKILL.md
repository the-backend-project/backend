---
name: fix
description: Start work on a GitHub issue. Use when the user says "Fix #N" (or invokes /fix N) — assigns the issue to the user and moves it to In Progress on the project board (if they have write access), creates a fresh branch off main in a worktree of its own, asks for confirmation of the plan unless the task is trivial, checks the change against the architecture rules, brings the documentation in line with the change, syncs with main, and opens a PR when the fix is complete.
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

1. **Check for earlier work on the issue.** The work happens in a worktree of its
   own (step 5), so local changes in the main checkout don't matter and must be
   left alone. Instead, look for a worktree or branch from an earlier start on the
   issue:

   ```sh
   git worktree list
   git branch --list 'issue-N-*'
   ```

   A worktree or branch found here may belong to another agent working on the issue
   right now, in this checkout or another one. Never continue in it on your own:
   tell the user what you found (path, branch, last commit, uncommitted changes) and
   ask whether it is their earlier work. Continue in it (skip step 5) only if they
   say so. Otherwise leave it untouched and work in a new worktree.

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
   Outside Air, or if the tool is unavailable, skip this.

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

5. **Branch off `<base>/main` in a new worktree.** Never switch branches in the main
   checkout: the user may have work in progress there, and other issues may be
   worked on at the same time. From the root of the main checkout, create the
   branch in a worktree under `.worktrees` (ignored by git):

   ```sh
   git fetch <base>
   git worktree add --no-track -b issue-N-<slug> .worktrees/issue-N-<slug> <base>/main
   cd .worktrees/issue-N-<slug>
   ```

   `<slug>` is the issue title lowercased, non-alphanumerics replaced by `-`,
   trimmed to a few words (e.g. `issue-136-timeout-rows-not-deleted`). If that
   branch or worktree already exists and the user did not say it is theirs (step 1),
   choose a different slug instead of reusing it.

   Do all the remaining steps in that worktree: edit files under its path and
   run git, Maven and the docs build there. When searching the main checkout,
   exclude `.worktrees` so other issues' worktrees don't show up.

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

7. **Check the change against the architecture rules.** Before committing, check the diff (`git diff <base>/main`)
   against the architecture rules in [docs/principles.md](../../../docs/principles.md): each layer talks to the
   others in its own concepts, and doesn't leak the concepts of the layer below through its abstraction. Between
   modules the module system already stops a new dependency on a package that isn't exported, and within a module
   the ArchUnit tests check the compiled classes where they exist. What no tool catches is a concept leaking as a
   name or a string, such as a table name in an exception or in a log message: look for the concepts of a lower
   layer, such as tables, keys, SQL, drivers or HTTP clients, appearing in a layer above them. If the change would
   leak a concept, redesign it before committing the change, or tell the user what would leak and why it can't be
   avoided.

8. **Make the documentation match the change.** Before pushing, check that the
   documentation describes what the branch does now:

   - Look up what the change touches (`git diff <base>/main --stat`) and grep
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
    Closes #N. Say which documentation was updated, or why none needed to change.
    EOF
    ```

    When working from a fork, push to the fork's remote and add
    `--head <fork-owner>:issue-N-<slug>` to `gh pr create`.

    Include `Closes #N` in the body so that merging closes the issue. Tell the user
    the PR's URL and the absolute path of the worktree again, since this is the
    message they read at the end. If the fix is not complete, for example
    because a question is still open or tests fail, don't open a PR. Tell the
    user what is left instead.

    Leave the worktree in place after opening the PR, since review changes are
    made there. Once the PR is merged, remove it and the local branch from the
    root of the main checkout:

    ```sh
    git worktree remove .worktrees/issue-N-<slug>
    git branch -D issue-N-<slug>
    ```
