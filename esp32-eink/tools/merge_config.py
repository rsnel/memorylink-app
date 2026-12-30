#!/usr/bin/env python3
"""Bring src/config.h up to date with src/config.example.h.

The new config.h is the example (its layout, comments, CONFIG_VERSION and
standard wiring), with every value you set yourself carried over: Wi-Fi,
server, password, certificate, frame id, panel settings, timing, and so on.
Defines of yours that the example doesn't have (e.g. an OTA password) are
kept at the end. The pins (PIN_*) always come from the example: the
standard wiring for each chip.

    python3 tools/merge_config.py            # writes src/config.h
    python3 tools/merge_config.py --dry-run  # only shows what would change

The old file is kept as src/config.h.bak-<random>.
"""

import argparse
import difflib
import os
import re
import secrets
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(HERE, "..", "src")

# Taken from the example, never from the old config.h.
ALWAYS_EXAMPLE = {"CONFIG_VERSION"}
DEFINE = re.compile(r"\s*#\s*define\s+([A-Za-z_][A-Za-z0-9_]*)")


def code_part(line):
    """The line without a // comment; a // inside "..." (a URL, base64 in a
    certificate) is not a comment."""
    in_str = False
    i = 0
    while i < len(line):
        c = line[i]
        if in_str:
            if c == "\\":
                i += 1
            elif c == '"':
                in_str = False
        elif c == '"':
            in_str = True
        elif line.startswith("//", i):
            return line[:i]
        i += 1
    return line


def has_comment(line):
    return code_part(line) != line


def defines(lines):
    """(name, first line, last line) of each #define outside /* */ comments,
    continuation lines (trailing backslash) included."""
    out = []
    in_comment = False
    i = 0
    while i < len(lines):
        line = lines[i]
        if in_comment:
            if "*/" in line:
                in_comment = False
            i += 1
            continue
        code = code_part(line)
        if has_comment(line) and line.rstrip().endswith("\\"):
            # A // comment ending in a backslash swallows the next line too
            # (as the compiler sees it): skip both.
            while lines[i].rstrip().endswith("\\") and i + 1 < len(lines):
                i += 1
            i += 1
            continue
        if "/*" in code and "*/" not in code.split("/*", 1)[1]:
            in_comment = True
        m = DEFINE.match(code)
        if not m:
            i += 1
            continue
        j = i
        # A backslash continues the define, but not inside a // comment.
        while code_part(lines[j]).rstrip().endswith("\\") and j + 1 < len(lines):
            j += 1
        out.append((m.group(1), i, j))
        i = j + 1
    return out


def is_pin(name):
    return name.startswith("PIN_")


def merge(old_text, example_text):
    old = old_text.splitlines()
    new = example_text.splitlines()
    mine = {}
    order = []
    for name, a, b in defines(old):
        if name in mine:
            if not is_pin(name):
                print(f"note: {name} is defined more than once in config.h; "
                      "the first one is used", file=sys.stderr)
            continue
        mine[name] = old[a:b + 1]
        order.append(name)

    example_names = set()
    result = []
    pos = 0
    for name, a, b in defines(new):
        example_names.add(name)
        result.extend(new[pos:a])
        if name in mine and name not in ALWAYS_EXAMPLE and not is_pin(name):
            result.extend(mine[name])
        else:
            result.extend(new[a:b + 1])
        pos = b + 1
    result.extend(new[pos:])

    extra = [n for n in order if n not in example_names and not is_pin(n)]
    if extra:
        result += ["", "// ---- your own settings (not in config.example.h) "
                   "-------------------------", ""]
        for n in extra:
            result.extend(mine[n])
    return "\n".join(result) + "\n", extra


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--config", default=os.path.join(SRC, "config.h"))
    ap.add_argument("--example", default=os.path.join(SRC, "config.example.h"))
    ap.add_argument("--dry-run", action="store_true", help="only show the changes")
    args = ap.parse_args()

    if not os.path.exists(args.config):
        sys.exit(f"{args.config} doesn't exist: copy config.example.h to it first")
    old_text = open(args.config, encoding="utf-8").read()
    example_text = open(args.example, encoding="utf-8").read()
    new_text, extra = merge(old_text, example_text)

    if new_text == old_text:
        print("config.h is already up to date")
        return
    diff = difflib.unified_diff(old_text.splitlines(), new_text.splitlines(),
                                "config.h (old)", "config.h (new)", lineterm="")
    print("\n".join(diff))
    if extra:
        print("\nkept at the end (not in the example): " + ", ".join(extra))
    if args.dry_run:
        print("\n(dry run: nothing written)")
        return
    backup = f"{args.config}.bak-{secrets.token_hex(3)}"
    os.rename(args.config, backup)
    with open(args.config, "w", encoding="utf-8") as f:
        f.write(new_text)
    print(f"\nwrote {args.config}; the old one is {backup}")


if __name__ == "__main__":
    main()
