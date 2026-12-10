"""Moves version.foundation on develop to the newest released Foundation-Android version.

Foundation's publish on develop creates a GitHub Release v<X.Y.Z> only after every module is on
mvn.endios.de (ENB-1703), so the newest release is a version the app can resolve. When it is
higher than version.foundation in version.gradle on develop, this commits the bump to develop.

Environment: GH_TOKEN (required), DRY_RUN ("true" changes nothing).
"""
import base64
import json
import os
import re
import sys
import urllib.error
import urllib.request

API = "https://api.github.com/repos/endiosGmbH"
LINE = re.compile(r'^version\.foundation = "([^"]+)"$', re.M)
PLAIN = re.compile(r"^\d+\.\d+\.\d+$")


def key(version):
    return tuple(int(part) for part in version.split("."))


def bumped(gradle, released):
    """version.gradle with version.foundation set to released, or None when no bump is due."""
    match = LINE.search(gradle)
    if not match:
        raise ValueError("version.gradle has no version.foundation line")
    current = match.group(1)
    if not PLAIN.match(released):
        return None
    # A non-plain current value (an -RC, a -LOCAL) was set by hand on purpose: leave it.
    if not PLAIN.match(current) or key(released) <= key(current):
        return None
    return gradle[:match.start(1)] + released + gradle[match.end(1):]


def call(method, path, body=None):
    req = urllib.request.Request(f"{API}/{path}", method=method,
                                 data=json.dumps(body).encode() if body else None)
    req.add_header("Authorization", f"Bearer {os.environ['GH_TOKEN']}")
    req.add_header("Accept", "application/vnd.github+json")
    with urllib.request.urlopen(req, timeout=30) as resp:
        return json.load(resp)


def main():
    try:
        released = call("GET", "endiosOneFoundation-Android/releases/latest")["tag_name"].lstrip("v")
    except urllib.error.HTTPError as error:
        if error.code == 404:
            print("Foundation-Android has no release yet; nothing to do.")
            return
        raise
    file = call("GET", "Android-Config/contents/version.gradle?ref=develop")
    gradle = base64.b64decode(file["content"]).decode()
    new = bumped(gradle, released)
    current = LINE.search(gradle).group(1)
    if new is None:
        print(f"version.foundation is {current}; newest release {released}; nothing to do.")
        return
    if os.environ.get("DRY_RUN") == "true":
        print(f"DRY_RUN: would move version.foundation {current} -> {released}.")
        return
    try:
        call("PUT", "Android-Config/contents/version.gradle", {
            "message": f"Bump version.foundation to {released}\n\n"
                       f"Foundation-Android v{released} is released. Committed by Jenkins (ENB-1703).",
            "content": base64.b64encode(new.encode()).decode(),
            "sha": file["sha"],
            "branch": "develop",
        })
    except urllib.error.HTTPError as error:
        if error.code == 409:  # develop moved between the read and the write; the next run retries
            print("version.gradle changed on develop meanwhile; retrying next run.", file=sys.stderr)
            return
        raise
    print(f"version.foundation {current} -> {released} on develop.")


if __name__ == "__main__":
    main()
