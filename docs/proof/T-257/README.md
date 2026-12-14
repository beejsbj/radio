# T-257: the plugin's data is private

Commit tested: `b8de4e1` (on `origin/main` `b4976d7`). bjslab runs went through `cockpit resources run --profile local-small`, from a uniquely named scratch clone with `.git` (removed after).

## Live modes before the change (read-only; names and modes only; 2026-12-14)

```
775 admin /home/admin/.hermes/plugin-data
775 admin /home/admin/.hermes/plugin-data/cockpit
775 admin /home/admin/.hermes/plugin-data/cockpit/app
775 admin /home/admin/.hermes/plugin-data/cockpit/app-archive
600 admin /home/admin/.hermes/plugin-data/cockpit/devices.json
644 admin /home/admin/.hermes/plugin-data/cockpit/history.db
644 admin /home/admin/.hermes/plugin-data/cockpit/history.db.pre-T-232-20261213T155038Z
644 admin /home/admin/.hermes/plugin-data/cockpit/history.db-shm
644 admin /home/admin/.hermes/plugin-data/cockpit/history.db-wal
```

`plugin-data/` also holds `hermes-mobile-push`, another plugin's folder: the change leaves it and `plugin-data/` itself alone. The `uploads/`, `feedback/` and `push.json` stores do not exist live yet; they are made private when first written. The gateway (`hermes`, pid 2017027) runs as `admin`, who owns every entry.

## Criterion 1: new files are private (plugin test, umask 022)

- Red against `main`'s source (new tests, bjslab): **9 failed, 1 passed**. The one pass was the symlink-refusal test, which passed for the wrong reason (script missing); it now needs the script's own message, and fails without it. Failures, for the stated reason: `history.db`, `-wal` and `-shm` 644; `app/latest.json` and the APK 644; the data folder 755 and the folders made above a fresh data folder 755; the adapter test on an empty data folder: `.`, `app`, `app/latest.json`, the APK and `history.db` not private.
- Green: `test_private_data.py` + `test_private_data_hermes.py` **10 passed**; full plugin suite **404 passed** on bjslab; Mac `plugin/test.sh` **403 passed, 1 skipped**.
- `test_private_data_hermes.py` starts the real adapter on an empty (755) data folder under umask 022, writes one of each kind through its own stores (device key, push registration, a history row, an attachment, a feedback record, a published APK), and asserts every folder is 700 and every file 600, `history.db-wal` and `history.db-shm` included, and the data folder itself.

## Criterion 2: existing data is tightened by `install.sh`

- `plugin/tighten-data.sh` (run by `install.sh` on `$HERMES_HOME/plugin-data/cockpit`), tested against a scratch folder with 775 folders and 644 files: afterwards 700 and 600, every file byte-identical, same modification time and owner, a sibling plugin's folder and the folder above untouched, symlinks followed never, a missing folder skipped, a symlinked data folder refused. Never run against the live folder.

## Criterion 3: the gateway still works (the merge agent's deploy check)

Not run by me (it needs the live gateway). The commands are in the PR body.

## Who serves the app folder

Only the gateway: `/cockpit/v0/app/latest` and `/app/apk` are routes of the plugin itself (`server.py`), behind the device key. On bjslab no web server or container mount names the path (nginx and traefik are listening on 80 and 443 under other users; `docker inspect` of every running container lists no mount whose path contains `hermes` or `plugin-data`; no config or user systemd unit under `~/.config` or `/etc/systemd/system` names the path; I could not read root's own configs, so this is evidence, not proof). So the folder is tightened with the rest.

## Round 2 (reviews 6324359849 and 6324413092), on bjslab via cockpit resources run, commit `770377b`

- Red: the round-2 tests against round 1's source (`aa271bc`'s adapter, `private.py`, `tighten-data.sh`, `install.sh`): **8 failed, 15 passed**. The failures are the link-following `make_file` and database-link tests, the trailing-slash refusal, a vanished file, an unreadable folder, `install.sh`'s order, and the two adapter tests (a configured `device_store` folder left alone; a failed tighten logged, not fatal).
- `tighten_sqlite`: with its body replaced by `return`, `test_tighten_sqlite_makes_side_files_that_already_exist_private` fails (`history.db-wal` and `-shm` stay 0o644); the other 22 tests are not about it.
- Green: `test_private_data.py` + `test_private_data_hermes.py` **23 passed**; full plugin suite **417 passed** on bjslab; Mac `plugin/test.sh` **416 passed, 1 skipped**.
- Also: the earlier "9 of the 10 red" count was stale; against the base all 10 round-1 tests fail. Round 1's criterion 2 test runs `tighten-data.sh` directly, and a separate test checks that `install.sh` calls it, after the code is in place and before it exits; no test runs `install.sh` itself (it needs Hermes Agent's CLI and the live checkout).

## Round 3 (re-checks 6324495128 and 6324509855; merge of main after #31), on bjslab via cockpit resources run, commit `99c71a5`

- Merge: `origin/main` (`9fd40d9`, after #31 and #40) merged, not rebased; the one conflict was `adapter.py`'s import block, with both lines kept.
- Red: the round-3 tests against round 2's source (`88b2d66`'s adapter, `private.py`, `attachments.py`, `feedback.py`, `tighten-data.sh`, `install.sh`): **7 failed, 39 passed** in the private-data tests, plus 1 failed in `test_scripts.py` (a failing earlier `hermes config set` made `install.sh` stop before the tightening). The failures: `link/.` and `link/./` past the symlink refusal, the setgid folder (a 2775 folder ended 2700 and the script exited 1: Linux only), `make_file` through a dangling link, an `uploads` link and a `feedback` link to an outside 755 folder changed, `install.sh`'s order, and the missing startup info line.
- `install.sh` itself, direct proof of criterion 2 (`test_install_makes_existing_plugin_data_private_and_changes_nothing_else`, with a stub `hermes`, in a throwaway `HERMES_HOME`): data at 775/644 ends 700/600 with byte-identical content and a sibling plugin's folder untouched. With the tighten call deleted from `install.sh`, it fails.
- Green: `test_private_data.py` + `test_private_data_hermes.py` + `test_scripts.py` **46 passed**; full plugin suite **439 passed** on bjslab; Mac `plugin/test.sh` **438 passed, 1 skipped**.

## Round 4 (reviews 6324610082 and 6324618859, at `31175b3`), on bjslab via cockpit resources run, commit `d53225e`

- Red: the round-4 tests against `31175b3`'s source: **9 failed, 44 passed**. The behaviour failures: a dangling `history.db` link was not refused (`DID NOT RAISE`: SQLite followed it and made the database outside the folder), `make_file` returned early for a link, a configured upload and feedback folder were tightened (and not said at startup), and `install.sh` did not say a tightening failure when a later step stopped it. Two of the nine (`tighten_file`, and the stores' `own_root`) are new interfaces, so they fail with an `AttributeError`/`TypeError` there.
- A guard, not red: `test_a_history_database_opened_normally_under_umask_022_is_600_with_600_side_files` checks the real `history.db`, `-wal` and `-shm` modes of a `MessageLog`. The normal path was never wrong, so it passes at `31175b3` too; it pins what Haiku found the dangling-link test did not cover.
- Green: the private-data and script tests **53 passed**; full plugin suite **446 passed** on bjslab; Mac `plugin/test.sh` **445 passed, 1 skipped**.
