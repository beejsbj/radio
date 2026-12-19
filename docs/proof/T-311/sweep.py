#!/usr/bin/env python3
"""T-311 (#44 round 4): every list entry in ReplyLengthRules has a row that goes red without it.

For each string in a listOf(...) or setOf(...) of ReplyLengthRules.kt, make a copy of the rules with that one entry
replaced by a word no one says ("zzqx", which matches nothing: the same as deleting it, and it keeps a one-entry set
typed). Compile the copies at once with the Kotlin compiler from the Gradle cache (no Gradle, nothing written to the
repo), run every row of ReplyLengthRulesTest against each copy, and print which row each deletion turns red, or
SURVIVED. Exit 1 if any entry survives or the unchanged rules fail a row.

    python3 docs/proof/T-311/sweep.py            # from the repository root

Needs java 17+ and kotlin-compiler-embeddable in ~/.gradle/caches (any Gradle build of this repo puts it there).
"""
import glob
import os
import re
import subprocess
import sys
import tempfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
RULES = os.path.join(ROOT, "app/call/src/main/kotlin/dev/burooj/cockpitradio/call/ReplyLengthRules.kt")
TABLE = os.path.join(ROOT, "app/call/src/test/kotlin/dev/burooj/cockpitradio/call/ReplyLengthRulesTest.kt")
NOBODY = "zzqx"


def jar(pattern):
    found = sorted(p for p in glob.glob(os.path.expanduser("~/.gradle/caches/modules-2/files-2.1/" + pattern))
                   if "sources" not in p)
    if not found:
        sys.exit("not in the Gradle cache: " + pattern)
    return found[-1]


def entries(source):
    """(offset, length, list name, entry) for every string literal inside a listOf(...) or setOf(...)."""
    out = []
    for call in re.finditer(r"(?:val (\w+)[^=]*= *)?(?:listOf|setOf)\(", source):
        depth, i = 1, call.end()
        while depth:
            depth += {"(": 1, ")": -1}.get(source[i], 0)
            i += 1
        name = call.group(1) or "inline at line %d" % (source.count("\n", 0, call.start()) + 1)
        for lit in re.finditer(r'"((?:[^"\\]|\\.)*)"', source[call.end():i - 1]):
            out.append((call.end() + lit.start(), len(lit.group(0)), name, lit.group(1)))
    return out


def compare(copies):
    """Run the same literal table against the original (first) and each mutant, without editing the checkout."""
    with tempfile.TemporaryDirectory(prefix="t311-sweep-") as work:
        return run_table(work, copies)


def run_table(work, copies):
    files = [os.path.join(work, "Stub.kt")]
    open(files[0], "w").write(
        "package dev.burooj.cockpitradio.call\nsealed interface JudgeAnswer { enum class ReplyLength { Long, Short, Usual } }\n")
    for k, text in enumerate(copies):
        text = text.replace("package dev.burooj.cockpitradio.call\n",
                            "package sweep.m%d\nimport dev.burooj.cockpitradio.call.JudgeAnswer\n" % k, 1)
        path = os.path.join(work, "M%d.kt" % k)
        open(path, "w").write(text)
        files.append(path)
    rows = re.findall(r'^\s*"((?:[^"\\]|\\.)*)" to (long|short|usual),?\s*$', open(TABLE).read(), re.M)
    judges = ",\n".join("    { s: String -> sweep.m%d.ReplyLengthRules.judge(s).name.lowercase() }" % k
                        for k in range(len(copies)))
    table = ",\n".join('    "%s" to "%s"' % (said.replace("$", "\\$"), length) for said, length in rows)
    main_kt = os.path.join(work, "Main.kt")
    open(main_kt, "w").write(
        "val judges = listOf<(String) -> String>(\n%s)\nval rows = listOf(\n%s)\n" % (judges, table) +
        # One line per copy: the numbers of the rows it fails.
        "fun main() { for (judge in judges) println(rows.indices.filter { "
        "judge(rows[it].first.replace(\"\\\\\\\"\", \"\\\"\")) != rows[it].second }.joinToString(\" \")) }\n")
    files.append(main_kt)
    # The repository's own Kotlin version.
    version = re.search(r'^kotlin = "([^"]+)"', open(os.path.join(ROOT, "app/gradle/libs.versions.toml")).read(), re.M).group(1)

    def kotlin(name):
        return jar("org.jetbrains.kotlin/%s/%s/*/%s-%s.jar" % (name, version, name, version))

    stdlib = kotlin("kotlin-stdlib")
    compiler = ":".join([
        kotlin("kotlin-compiler-embeddable"),
        kotlin("kotlin-daemon-embeddable"),
        kotlin("kotlin-script-runtime"),
        jar("org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/*/*/kotlinx-coroutines-core-jvm-*.jar"),
        jar("org.jetbrains/annotations/*/*/annotations-*.jar"),
        stdlib,
    ])
    out = os.path.join(work, "out")
    built = subprocess.run(["java", "-cp", compiler, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
                            "-nowarn", "-cp", stdlib, "-d", out] + files, capture_output=True, text=True)
    if built.returncode:
        sys.exit(built.stdout + built.stderr)
    ran = subprocess.run(["java", "-cp", out + ":" + stdlib, "MainKt"], capture_output=True, text=True, check=True)
    red = [set(map(int, line.split())) for line in ran.stdout.splitlines()]
    if len(red) != len(copies):
        sys.exit("Expected one result per copy")
    return rows, red, version


def main():
    source = open(RULES).read()
    found = entries(source)
    copies = [source] + [source[:at] + '"%s"' % NOBODY + source[at + size:] for at, size, _, _ in found]
    rows, red, version = compare(copies)
    print("ReplyLengthRules: %d list entries; table: %d rows; Kotlin %s" % (len(found), len(rows), version))
    print("unchanged rules: %s" % ("all rows pass" if not red[0] else
                                   "; ".join('red: "%s" (wants %s)' % rows[r] for r in sorted(red[0]))))
    survived = 0
    for (_, _, name, entry), fails in zip(found, red[1:]):
        # Caught: a row the unchanged rules pass goes red.
        new = sorted(fails - red[0])
        survived += not new
        print('%-14s "%s" deleted -> %s' % (name, entry, 'red: "%s" (wants %s)' % rows[new[0]] + (
            " and %d more" % (len(new) - 1) if len(new) > 1 else "") if new else "SURVIVED"))
    print("caught %d of %d deletions; %d survived" % (len(found) - survived, len(found), survived))
    sys.exit(1 if survived or red[0] else 0)


if __name__ == "__main__":
    main()
