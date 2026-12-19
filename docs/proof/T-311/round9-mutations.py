"""Run with python3 docs/proof/T-311/round9-mutations.py. Compile in a temporary directory, like sweep.py."""
from pathlib import Path

import sweep

# Change one part of the grammar at a time. sweep.py separately removes each entire alternative.
changes = {
    "allow any prefix": ('Regex(OPENER +', 'Regex(".*" + OPENER +'),
    "allow any suffix": ('")(?: please)?"', '")(?: please)?.*"'),
    "allow any intervening words": ('val SUBJECT = "(?:', 'val SUBJECT = "(?:.*|'),
    "accept any subject after a modal": ("|will) you|", "|will) .+|"),
    "drop polite requests": ("Regex(OPENER +", "Regex("),
    "accept any recipient": ("tell (?:me|us) everything", "tell .* everything"),
    "give to someone else": ("(?:give|tell) (?:me|us)", "(?:give|tell) .+"),
    "go through a task": ("go (?:through|over) it", "go (?:through|over) .*"),
    "let run take a direct object": ("|take) (?:me|us) through", "|take)(?: (?:me|us) through)?"),
    "treat any fully as depth": ("|thoroughly)", "|thoroughly)|.*fully.*"),
    "discard quotes": ("transcript.lowercase().trim()", """transcript.lowercase().trim('"')"""),
    "discard internal sentence breaks": ('"[,', '"[.,'),
    "drop commas as pauses": ('"[,', '"['),
    "allow a bare verb": ("(?: to me)? $PAUSE$MANNER", "(?: to me)?(?: $PAUSE$MANNER)?"),
    "lose the mixed-ask check": ("if (mixed(turn))", "if (false)"),
    "lose the whole-turn limit": ("if (limits.any", "if (false && limits.any"),
    "lose the negation check": ("if (turn.words.any(::negation))", "if (false)"),
}

source = Path(sweep.RULES).read_text()
copies = [source]
for label, (old, new) in changes.items():
    if source.count(old) != 1:
        raise SystemExit(f"{label} no longer targets exactly one edit")
    copies.append(source.replace(old, new))
rows, failures, _ = sweep.compare(copies)
if failures[0]:
    raise SystemExit(f"Unchanged rules fail {len(failures[0])} rows")
for label, red in zip(changes, failures[1:]):
    print(label, len(red), rows[min(red)] if red else "SURVIVED")
if not all(failures[1:]):
    raise SystemExit(1)
