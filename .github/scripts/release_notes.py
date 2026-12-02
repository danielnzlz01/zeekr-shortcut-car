#!/usr/bin/env python3
"""
Build the GitHub Release body for a given version.

Takes the matching section out of CHANGELOG.md so each release shows its own
changes instead of the same boilerplate every time, then appends the standing
safety / attribution text.

A stable version (no suffix) is introduced by its changelog section as a whole: that
section carries its own headings, written as ### in CHANGELOG.md and promoted to ## here.
Test builds (-alpha, -beta) list the section under "What changed".

Usage:  python3 .github/scripts/release_notes.py 0.3.0-alpha > RELEASE_NOTES.md
"""
import io
import os
import re
import sys

APP_NAME = "Zeekr Shortcut (Modified Fork)"
REPO = "https://github.com/danielnzlz01/zeekr-shortcut-car"


def changelog_section(version):
    """Return the body of the '## [<version>]' section, or None."""
    path = "CHANGELOG.md"
    if not os.path.exists(path):
        return None
    text = io.open(path, encoding="utf-8").read()
    lines = text.split("\n")

    start = None
    for i, line in enumerate(lines):
        if line.startswith("## ") and ("[" + version + "]") in line:
            start = i + 1
            break
    if start is None:
        return None

    end = len(lines)
    for i in range(start, len(lines)):
        if lines[i].startswith("## "):
            end = i
            break

    body = "\n".join(lines[start:end]).strip()
    return body if body else None


def promote_headings(section):
    """### in CHANGELOG.md (so the section parser keeps them) become ## in the release."""
    return "\n".join("## " + line[4:] if line.startswith("### ") else line
                     for line in section.split("\n"))


def main():
    version = sys.argv[1] if len(sys.argv) > 1 else "unknown"
    fallback_version = sys.argv[2] if len(sys.argv) > 2 else ""
    stable = "-" not in version

    out = []
    out.append("## " + APP_NAME + " " + version)
    out.append("")

    section = changelog_section(version)
    if not section and fallback_version:
        section = changelog_section(fallback_version)
    if not section:
        m = re.match(r"^(\d+\.\d+\.\d+)\.\d+(-.+)?$", version)
        if m:
            section = changelog_section(m.group(1) + (m.group(2) or ""))
    if stable:
        if section:
            out.append(promote_headings(section))
            out.append("")
    else:
        out.append("Download the `.apk` below (or use **Settings \u2192 Updates & about \u2192 Check** directly on the head unit).")
        out.append("")
        if section:
            out.append("## What changed")
            out.append("")
            out.append(section)
            out.append("")

    out.append("## Safety")
    out.append("")
    out.append("Experimental, unofficial software. Not affiliated with, approved by, or endorsed "
               "by ZEEKR, and not certified for any vehicle safety function.")
    out.append("")
    out.append("- Try anything new in a stationary vehicle first.")
    out.append("- It does not replace the factory dash cam, reversing camera or blind-spot monitor.")
    out.append("- Do not operate it while driving, and do not judge distances or obstacles from "
               "its picture.")
    out.append("- Recordings on the USB drive are not encrypted and can contain faces and plate "
               "numbers. Follow your local law.")
    out.append("")

    out.append("## Credits")
    out.append("")
    out.append("Released under **GPL-3.0**. Based on "
               "[Zeekr Shortcut](https://github.com/dts88/zeekr-shortcut-car) by dts88 and "
               "[EVCam](https://github.com/suyunkai/EVCam) by suyunkai. "
               "ntfy alerts designed by [Fab (Fabbbrrr)](https://github.com/Fabbbrrr).")
    out.append("")
    sys.stdout.write("\n".join(out) + "\n")


if __name__ == "__main__":
    main()
