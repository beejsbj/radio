#!/usr/bin/env python3
"""Switch off, one at a time, each behaviour the plugin's attachment tests name, in a throwaway copy of the
tree, and report which tests go red. A mutation that leaves every test green means a test guards nothing. (The cap while a file is being read
exists to bound memory, not the outcome: the size check after it gives the same answer, so only both together
are mutated.)

    python3 docs/proof/T-223/mutation-check.py            # from the repository root
"""
import os, re, shutil, subprocess, sys, tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]

MUTATIONS = [
    ("size limit not enforced (neither on arrival nor afterwards)", "plugin/cockpit/attachments.py",
     "        if sum(len(u.data) for u in uploads) > self.max_total_bytes or any(len(u.data) > self.max_bytes for u in uploads):\n            raise self.too_large()\n", "",
     "plugin/cockpit/server.py",
     "                    if len(data) > store.max_bytes or total > store.max_total_bytes:\n                        raise store.too_large()\n", ""),
    ("every file counts as plain text", "plugin/cockpit/attachments.py",
     "    raise UnsupportedType(", "    return 'text/plain'\n    raise UnsupportedType("),
    ("type taken from the declared type, not the bytes", "plugin/cockpit/attachments.py",
     "    image = _image_type(data)\n    if image:\n        return image\n", "    image = None\n"),
    ("file count not limited (neither on arrival nor afterwards)", "plugin/cockpit/attachments.py",
     "        if len(uploads) > self.max_count:\n            raise self.too_many()\n", "",
     "plugin/cockpit/server.py",
     "                if len(uploads) >= store.max_count:\n                    raise store.too_many()\n", ""),
    ("uploads and downloads skip the device key", "plugin/cockpit/server.py",
     "        if device is None:\n            logger.warning(\"cockpit: refused a request without a valid device key",
     "        if device is None and not request.path.endswith(\"/messages\") and \"/attachments/\" not in request.path:\n            logger.warning(\"cockpit: refused a request without a valid device key"),
    ("retention never deletes", "plugin/cockpit/attachments.py",
     "            if at > cutoff:\n                continue\n", "            continue\n"),
    ("uploads world-readable", "plugin/cockpit/attachments.py",
     "os.O_EXCL, 0o600)", "os.O_EXCL, 0o644)"),
    ("file name used in the stored path", "plugin/cockpit/attachments.py",
     "                path = self.root / attachment_id\n", "                path = self.root / (attachment_id + '_' + clean_name(upload.name))\n"),
    ("file name logged", "plugin/cockpit/server.py",
     "                uploads.append(Upload(clean_name(part.filename)", "                logger.info('upload %s', part.filename); uploads.append(Upload(clean_name(part.filename)"),
    ("a failed send keeps the files", "plugin/cockpit/server.py",
     "            if stored and accepted is None:", "            if False and stored and accepted is None:"),
    ("a retry stores the file again", "plugin/cockpit/server.py",
     "                if earlier is not None:\n                    if earlier[\"text\"] != text or", "                if False and earlier is not None:\n                    if earlier[\"text\"] != text or"),
    ("other files under the same id are not a conflict", "plugin/cockpit/server.py",
     " or tuple(a.get(\"sha256\") for a in earlier[\"attachments\"]) != signature[1]:", ":"),
    ("history forgets attachments", "plugin/cockpit/history.py",
     "json.dumps(data.get(\"attachments\") or [], separators=(\",\", \":\"))", "'[]'"),
    ("a voice turn may carry attachments", "plugin/cockpit/server.py",
     "        if uploads and kind != contract.DEFAULT_MESSAGE_KIND:", "        if False:"),
    ("an attachment of another bot is served", "plugin/cockpit/attachments.py",
     "note.get(\"bot\") != bot or ", ""),
]

def run_tests(tree: Path) -> tuple[int, str]:
    env = dict(os.environ)
    out = subprocess.run(["bash", str(tree / "plugin/test.sh"), "cockpit/tests/test_attachments.py", "-q", "-x", "--no-header"],
                         cwd=tree, capture_output=True, text=True, env=env)
    return out.returncode, (out.stdout + out.stderr)

def main() -> int:
    survivors = []
    for name, *edits in MUTATIONS:
        with tempfile.TemporaryDirectory(prefix="t223-mutant-") as tmp:
            tree = Path(tmp) / "repo"
            shutil.copytree(ROOT, tree, ignore=shutil.ignore_patterns(".git", "build", ".gradle", "__pycache__", ".pytest_cache"))
            for rel, old, new in zip(edits[0::3], edits[1::3], edits[2::3]):
                target = tree / rel
                text = target.read_text()
                if old not in text:
                    print(f"!! {name}: the code to mutate is not where this script expects it ({rel})"); return 2
                target.write_text(text.replace(old, new, 1))
            code, output = run_tests(tree)
            failed = re.findall(r"^FAILED \S+::(\S+)", output, re.M)
            status = "RED  " if code != 0 else "GREEN"
            print(f"{status} {name}" + (f"  -> {failed[0]}" if failed else ""))
            if code == 0:
                survivors.append(name)
    print("\nsurvivors (tests that guard nothing):", survivors or "none")
    return 1 if survivors else 0

sys.exit(main())
