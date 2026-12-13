# T-233 guard hardening (Opus findings 2 and 3 on #15): red first

Through the real build: `radio-mac-gradle <worktree> checkNoTrackedKeys`, with each file force-added to git (`git add -f`) and removed afterwards.

## Red: the guard as it is on main (c472582)
```
(running the guard as it is on main)
## 1. clean tree
BUILD SUCCESSFUL in 5s
exit=0
## 2. tracked non-ASCII dé.keystore
BUILD SUCCESSFUL in 5s
1 actionable task: 1 executed
exit=0
## 3. tracked signing/debug-key.bin
BUILD SUCCESSFUL in 5s
1 actionable task: 1 executed
exit=0
## 4. tracked old.pfx
BUILD SUCCESSFUL in 5s
exit=0
## 5. after git rm --cached
BUILD SUCCESSFUL in 5s
exit=0
 M .gitignore
 M docs/dev.md
?? app/check-tracked-keys.sh
?? app/test-check-tracked-keys.sh
```

Every case exits 0: a tracked `dé.keystore` (git quotes non-ASCII names, so the `.keystore` suffix never matches), a tracked `signing/debug-key.bin` (the staging name docs/dev.md gives) and a tracked `old.pfx` all pass.

## Green: with app/check-tracked-keys.sh (this PR)
```
## 1. clean tree
BUILD SUCCESSFUL in 10s
exit=0
## 2. tracked non-ASCII dé.keystore
> Task :app:checkNoTrackedKeys FAILED

* What went wrong:
Execution failed for task ':app:checkNoTrackedKeys' (registered in build file 'app/build.gradle.kts').
> Git tracks a signing key: dé.keystore.
  Remove it with `git rm --cached`; keys live outside the repo (docs/dev.md).
exit=1
## 3. tracked signing/debug-key.bin
> Task :app:checkNoTrackedKeys FAILED

* What went wrong:
Execution failed for task ':app:checkNoTrackedKeys' (registered in build file 'app/build.gradle.kts').
> Git tracks a signing key: signing/debug-key.bin.
  Remove it with `git rm --cached`; keys live outside the repo (docs/dev.md).
exit=1
## 4. tracked old.pfx
> Task :app:checkNoTrackedKeys FAILED
> Git tracks a signing key: old.pfx.
BUILD FAILED in 5s
exit=1
## 5. after git rm --cached
BUILD SUCCESSFUL in 6s
exit=0
```

## The rule's own tests

`app/test-check-tracked-keys.sh` (18 checks at first, 50 now; bash, temporary repos): red before the script existed (17 of 18 failed: command not found; the 18th passed vacuously), green after. It covers every extension in any case, a space, a newline and a non-ASCII name, `signing/` at any depth, names that only look like keys (`keystore.txt`, `notes.pem.md`), the message, and the no-git skip.


---

## Review of this PR at `c9cb723` (Haiku): the test was vacuous; fixed

**The blocker.** `tracked()` in `app/test-check-tracked-keys.sh` ran inside `$(...)`, so its counter never advanced and
every call reused one repository: after the first key file, every later "is refused" check passed on that first file.
Proof that it didn't bite, the old test against the old rule with `.pfx` and `.bks` removed (and then `.keystore`):

```
ok   no git: skipped
all passed
ok   the clean file isn't named
ok   no git: skipped
2 failed
```

(first run: the rule no longer refuses `.pfx`/`.bks`, and the old test still says "all passed". Second run: dropping `.keystore` is noticed, by two checks, because the shared repository's first tracked file was a `.keystore`.)

**The fix.** Each call makes its own repository (`mktemp -d`), and the test checks that the repository tracks exactly what
was asked. Rewritten tests against the *old* script (`c9cb723`): 29 checks, **8 fail** for the stated reasons:

```
FAIL tracked server.key is refused: expected [1], got [0]
FAIL tracked Dir/SERVER.KEY is refused: expected [1], got [0]
FAIL a name with a trailing space is refused: expected [1], got [0]
FAIL a name with trailing spaces and a tab is refused: expected [1], got [0]
FAIL a corrupt index fails closed: expected [2], got [0]
FAIL and says it couldn't check: expected [0], got [1]
FAIL a checkout with no git installed fails closed: expected [2], got [0]
FAIL and names git: expected [0], got [1]
```

Those are the other findings: a trailing-space name (2), a corrupt index and a missing git failing open (3), `*.key` (5).

**Fixed in the script.** Trailing whitespace is ignored when matching a name (2). When DIR is inside a git checkout and the guard
can't look (git missing, a corrupt index), it exits 2 with "Couldn't check whether git tracks a signing key: …" instead of passing (3).
It still skips (exit 0) where there is no `.git` at all. `*.key` is refused and ignored (5); no `*.key` is tracked on main, so none
is legitimate. `docs/dev.md`'s Guard bullet lists the real set (4). Gradle's task prints a fallback message when the script
says nothing (6).

**The test bites: mutants.** `app/proof/mutate-check-tracked-keys.sh` breaks the rule twelve ways, one at a time, and runs the
same test against each. The real script is green; every mutant turns the test red (exit 1):

```
the real script                                      exit 0, 0 failing checks
mutant: drop .pfx and .bks                           exit 1, 2 failing checks  (first: FAIL tracked old.pfx is refused: expected [1], got [0])
mutant: drop .keystore                               exit 1, 6 failing checks  (first: FAIL tracked app/debug.keystore is refused: expected [1], got [0])
mutant: drop .jks                                    exit 1, 3 failing checks  (first: FAIL tracked Release.JKS is refused: expected [1], got [0])
mutant: drop .pkcs12 and .p12                        exit 1, 2 failing checks  (first: FAIL tracked k.pkcs12 is refused: expected [1], got [0])
mutant: drop .pem                                    exit 1, 2 failing checks  (first: FAIL tracked cert.pem is refused: expected [1], got [0])
mutant: drop .key                                    exit 1, 2 failing checks  (first: FAIL tracked server.key is refused: expected [1], got [0])
mutant: drop the signing/ folder rule                exit 1, 2 failing checks  (first: FAIL the Daytona staging folder is refused, whatever the file is called: expected [1], g
mutant: read git ls-files without -z                 exit 1, 5 failing checks  (first: FAIL a non-ASCII name is refused: expected [1], got [0])
mutant: case-sensitive match                         exit 1, 3 failing checks  (first: FAIL tracked Release.JKS is refused: expected [1], got [0])
mutant: keep trailing whitespace                     exit 1, 2 failing checks  (first: FAIL a name with a trailing space is refused: expected [1], got [0])
mutant: fail open (exit 0 when it can't look)        exit 1, 2 failing checks  (first: FAIL a corrupt index fails closed: expected [2], got [0])
mutant: ignore a missing git binary                  exit 1, 1 failing checks  (first: FAIL and says git isn't installed, not a stray command error: expected [0], got [1])
all mutants caught
```

(One mutant first survived: removing the explicit "git isn't installed" check changed nothing, because the next git call fails
closed with the same exit code. The test now also requires the plain message, which that mutant lacks.)

**Green.** `app/test-check-tracked-keys.sh`: 29 checks, all pass.

**Through the real build** (Mac lane, key at `~/.cockpit-radio/debug.keystore`, outside the repo):

```
## tracked server.key, through Gradle
> Git tracks a signing key: server.key.
BUILD FAILED in 10s
exit=1
## assembleDebug, key outside the repo
BUILD SUCCESSFUL in 7s
exit=0
Signer #1 certificate SHA-256 digest: 8063da543d9e65ccf8ec4267e0710439f67af51d4990720f0ae36bef236a98ca
```

(The 7 s is a mostly up-to-date build: the sources hadn't changed since the earlier `assembleDebug` of this branch; `checkNoTrackedKeys` has no outputs, so it runs every time.)


---

## Review of this PR at `7c3f0c0` (Hydrogen, Haiku): the `.git` walk-up; fixed

**What they found.** The guard decided "is this a checkout?" itself, by looking for a `.git` folder. That is wrong for a
dangling `.git` link, a `GIT_DIR`, a worktree and a submodule, and the suite had no subfolder or worktree case. The test's own
`mktemp`, `rm -rf` and `chmod` paths were unguarded too.

**The fix.** Git decides: `git rev-parse --show-toplevel` finds the checkout, `git ls-files -z --recurse-submodules` lists it.
The guard skips (exit 0) only when git says "not a git repository" *and* nothing looks like one: no `GIT_DIR`, and no `.git` entry
of any kind (folder, file, dangling link) here or in a parent folder. Anything else it can't read exits 2. Every `mktemp` has
`|| exit 1` (or `|| cannot ...`) and every `rm -rf`/`chmod` path has `${work:?}`. The guard's stderr temp file is a `mktemp` file too.

**Red first.** The new tests against the old guard (`7c3f0c0`), 8 failing for the stated reasons:

```
FAIL a key tracked inside a submodule: expected [1], got [0]
FAIL and named with its path: expected [0], got [1]
FAIL GIT_DIR and GIT_WORK_TREE set, no .git entry: a tracked key is refused: expected [1], got [0]
FAIL GIT_DIR set alone, from a folder outside the tree: fails closed: expected [2], got [0]
FAIL GIT_DIR pointing nowhere: fails closed, not skipped: expected [2], got [0]
FAIL a dangling .git symlink fails closed: expected [2], got [0]
FAIL and says it couldn't check: expected [0], got [1]
FAIL a dangling .git symlink in a parent folder too: expected [2], got [0]
```

(The subfolder and worktree cases pass against the old walk-up; they are there to kill mutants A and B below.)

**Green.** `app/test-check-tracked-keys.sh`: 45 checks, all pass.

**Mutants: 20, all red** (`app/proof/mutate-check-tracked-keys.sh`; A is `-e` to `-d`, B is no walk-up, as Haiku asked):

```
the real script                                      exit 0, 0 failing checks
mutant: drop .pfx and .bks                           exit 1, 2 failing checks  (first: FAIL tracked old.pfx is refused: expected [1], got [0])
mutant: drop .keystore                               exit 1, 11 failing checks  (first: FAIL tracked app/debug.keystore is refused: expected [1], got [0])
mutant: drop .jks                                    exit 1, 5 failing checks  (first: FAIL tracked Release.JKS is refused: expected [1], got [0])
mutant: drop .pkcs12 and .p12                        exit 1, 2 failing checks  (first: FAIL tracked k.pkcs12 is refused: expected [1], got [0])
mutant: drop .pem                                    exit 1, 4 failing checks  (first: FAIL tracked cert.pem is refused: expected [1], got [0])
mutant: drop .key                                    exit 1, 2 failing checks  (first: FAIL tracked server.key is refused: expected [1], got [0])
mutant: drop the signing/ folder rule                exit 1, 2 failing checks  (first: FAIL the Daytona staging folder is refused, whatever the file is called: expected [1], got)
mutant: case-sensitive match                         exit 1, 3 failing checks  (first: FAIL tracked Release.JKS is refused: expected [1], got [0])
mutant: keep trailing whitespace                     exit 1, 2 failing checks  (first: FAIL a name with a trailing space is refused: expected [1], got [0])
mutant: read git ls-files without -z                 exit 1, 5 failing checks  (first: FAIL a non-ASCII name is refused: expected [1], got [0])
mutant: skip submodules (no --recurse-submodules)    exit 1, 2 failing checks  (first: FAIL a key tracked inside a submodule: expected [1], got [0])
mutant: list from the folder, not the top of the checkout exit 1, 3 failing checks  (first: FAIL a key tracked at the top, guard run from app/: expected [1], got [0])
mutant: A: .git test is -d (a link or file is not a checkout) exit 1, 3 failing checks  (first: FAIL a dangling .git symlink fails closed: expected [2], got [0])
mutant: A2: .git test misses a dangling link (-e only) exit 1, 3 failing checks  (first: FAIL a dangling .git symlink fails closed: expected [2], got [0])
mutant: B: no walk-up (only this folder is looked at) exit 1, 1 failing checks  (first: FAIL a dangling .git symlink in a parent folder too: expected [2], got [0])
mutant: E: GIT_DIR is not a sign of a checkout       exit 1, 1 failing checks  (first: FAIL GIT_DIR pointing nowhere: fails closed, not skipped: expected [2], got [0])
mutant: skip on 'not a repository' without the second opinion exit 1, 4 failing checks  (first: FAIL GIT_DIR pointing nowhere: fails closed, not skipped: expected [2], got [0])
mutant: fail open (exit 0 when it can't look)        exit 1, 7 failing checks  (first: FAIL a corrupt index fails closed: expected [2], got [0])
mutant: ignore a missing git binary                  exit 1, 2 failing checks  (first: FAIL a checkout with no git installed fails closed: expected [2], got [0])
mutant: no check on mktemp                           exit 1, 1 failing checks  (first: FAIL and says so: expected [0], got [1])
all mutants caught
```


---

## Last round, on `7ede496` (Haiku: one blocker, four small items)

**Blocker: the temporary directory was made before the skip decision.** With GNU `mktemp` (bjslab: `TMPDIR=/nonexistent mktemp -d`
fails, exit 1; macOS falls back to its default folder) a plain upload with no `.git` exited 2 instead of skipping. The guard now asks
git (`rev-parse --show-toplevel`, no temporary file needed) and decides skip or refuse first; only a checkout makes the temporary directory.

**Small items.**
- Haiku 3: the test runs the guard with `LANG`/`LC_ALL` set to German, with a stand-in `git` that answers in German whenever `LC_ALL`
  isn't `C` (this Mac's git has no translations, so a real locale can't bite). Mutant H (no `export LC_ALL=C`) is red.
- Haiku 5 and 6: the script's header and `docs/dev.md` say that `GIT_DIR` overrides the folder's own `.git`, and that an unusable
  `TMPDIR` falls back on macOS but refuses on Linux (in a checkout; with no checkout it skips on both).
- Haiku 7: `.jceks`, `.pk12` and `.p8` are refused, ignored and documented. `git ls-files` shows none tracked today.
- Haiku 4 (a superproject's key seen from inside a submodule's folder) is latent, because this repo has no submodules. Left as it is,
  and noted in the script's header.

**Red first.** The new tests against the previous guard (`7ede496`): 4 fail, for the stated reasons.

```
FAIL tracked old.jceks is refused: expected [1], got [0]
FAIL tracked k.PK12 is refused: expected [1], got [0]
FAIL tracked AuthKey_ABC.p8 is refused: expected [1], got [0]
FAIL no temporary directory, no checkout: skipped: expected [0], got [2]
```

(The locale test passes against the old guard: it exists to kill mutant H.)

**Green.** `app/test-check-tracked-keys.sh`: 50 checks, all pass.

**Mutants: 23, all red** (new: drop `.jceks .pk12 .p8`, H no `LC_ALL=C`, I temporary directory made before the decision):

```
the real script                                      exit 0, 0 failing checks
mutant: drop .pfx and .bks                           exit 1, 2 failing checks  (first: FAIL tracked old.pfx is refused: expected [1], got [0])
mutant: drop .keystore                               exit 1, 11 failing checks  (first: FAIL tracked app/debug.keystore is refused: expected [1], got [0])
mutant: drop .jks                                    exit 1, 5 failing checks  (first: FAIL tracked Release.JKS is refused: expected [1], got [0])
mutant: drop .pkcs12 and .p12                        exit 1, 2 failing checks  (first: FAIL tracked k.pkcs12 is refused: expected [1], got [0])
mutant: drop .jceks .pk12 .p8                        exit 1, 3 failing checks  (first: FAIL tracked old.jceks is refused: expected [1], got [0])
mutant: drop .pem                                    exit 1, 4 failing checks  (first: FAIL tracked cert.pem is refused: expected [1], got [0])
mutant: drop .key                                    exit 1, 2 failing checks  (first: FAIL tracked server.key is refused: expected [1], got [0])
mutant: drop the signing/ folder rule                exit 1, 2 failing checks  (first: FAIL the Daytona staging folder is refused, whatever the file is called: expected [1], got)
mutant: case-sensitive match                         exit 1, 4 failing checks  (first: FAIL tracked Release.JKS is refused: expected [1], got [0])
mutant: keep trailing whitespace                     exit 1, 2 failing checks  (first: FAIL a name with a trailing space is refused: expected [1], got [0])
mutant: read git ls-files without -z                 exit 1, 5 failing checks  (first: FAIL a non-ASCII name is refused: expected [1], got [0])
mutant: skip submodules (no --recurse-submodules)    exit 1, 2 failing checks  (first: FAIL a key tracked inside a submodule: expected [1], got [0])
mutant: list from the folder, not the top of the checkout exit 1, 3 failing checks  (first: FAIL a key tracked at the top, guard run from app/: expected [1], got [0])
mutant: A: .git test is -d (a link or file is not a checkout) exit 1, 3 failing checks  (first: FAIL a dangling .git symlink fails closed: expected [2], got [0])
mutant: A2: .git test misses a dangling link (-e only) exit 1, 3 failing checks  (first: FAIL a dangling .git symlink fails closed: expected [2], got [0])
mutant: B: no walk-up (only this folder is looked at) exit 1, 1 failing checks  (first: FAIL a dangling .git symlink in a parent folder too: expected [2], got [0])
mutant: E: GIT_DIR is not a sign of a checkout       exit 1, 1 failing checks  (first: FAIL GIT_DIR pointing nowhere: fails closed, not skipped: expected [2], got [0])
mutant: skip on 'not a repository' without the second opinion exit 1, 4 failing checks  (first: FAIL GIT_DIR pointing nowhere: fails closed, not skipped: expected [2], got [0])
mutant: fail open (exit 0 when it can't look)        exit 1, 7 failing checks  (first: FAIL a corrupt index fails closed: expected [2], got [0])
mutant: ignore a missing git binary                  exit 1, 2 failing checks  (first: FAIL a checkout with no git installed fails closed: expected [2], got [0])
mutant: H: no LC_ALL=C (a translated git isn't recognised) exit 1, 1 failing checks  (first: FAIL a translated git still reads as 'no checkout' (runs git with LC_ALL=C): expected [0],)
mutant: I: temporary directory made before the checkout decision exit 1, 1 failing checks  (first: FAIL no temporary directory, no checkout: skipped: expected [0], got [2])
mutant: no check on mktemp                           exit 1, 1 failing checks  (first: FAIL and says so: expected [0], got [1])
all mutants caught
```
