"""Prints what a pyproject.toml needs to run and to be tested, one per line."""
import sys
import tomllib

try:
    project = tomllib.load(sys.stdin.buffer)
except (tomllib.TOMLDecodeError, UnicodeDecodeError):
    sys.exit(0)                # one with mistakes asks for nothing, which is an answer
table = project.get("project", {})
groups = project.get("dependency-groups", {})
wanted = {"test", "tests", "testing", "dev"}


def group(name, seen=()):
    for entry in groups.get(name, []):
        if isinstance(entry, str):
            yield entry
        elif entry.get("include-group") not in (None, *seen):
            yield from group(entry["include-group"], (*seen, name))


found = list(table.get("dependencies", []))
for name, entries in table.get("optional-dependencies", {}).items():
    if name.lower() in wanted:
        found.extend(entries)
for name in groups:
    if name.lower() in wanted:
        found.extend(group(name))
own = table.get("name", "").lower()
print("\n".join(line for line in dict.fromkeys(found) if not own or line.lower().split("[")[0].strip() != own))
