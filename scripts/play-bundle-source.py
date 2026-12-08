"""Derive the source metadata for a local Play release bundle."""

import argparse
import json
import os
import re
import subprocess
from pathlib import Path

MODULES = ("chronicle", "chronicle-api", "chronicle-models")
SHA = r"[0-9a-f]{40}"


def git(repo, *args):
    return subprocess.check_output(["git", "-C", repo, *args], text=True, timeout=30,
                                   env={**os.environ, "GIT_TERMINAL_PROMPT": "0"}).strip()


def clean_revision(path, name):
    if Path(git(path, "rev-parse", "--show-toplevel")).resolve() != path:
        raise ValueError(f"{name} must be a Git checkout at {path}")
    if git(path, "status", "--porcelain", "--untracked-files=all", "--ignore-submodules=none"):
        raise ValueError(f"{name} checkout is dirty")
    return git(path, "rev-parse", "--verify", "HEAD")


def require_reachable(path, revision, name, repositories):
    origin = git(path, "config", "--get", "remote.origin.url")
    match = re.fullmatch(r"(?:https://github\.com/|(?:ssh://)?git@github\.com[:/])uzaira0/([a-z0-9-]+)(?:\.git)?", origin)
    if not match or match[1] not in repositories:
        raise ValueError(f"{name} origin is not the Chronicle release source on GitHub")
    advertised = {line.split()[0] for line in git(path, "ls-remote", "--heads", "origin").splitlines()}
    containing_tips = set(git(path, "for-each-ref", "--format=%(objectname)",
                              f"--contains={revision}", "refs/remotes/origin/").splitlines())
    if not advertised.intersection({revision, *containing_tips}):
        raise ValueError(f"{name} commit is not reachable on origin from the known branch tips. Fetch origin and retry.")


def source_metadata(android, api, models):
    paths = dict(zip(MODULES, (android.resolve(), api.resolve(), models.resolve()), strict=True))
    platform = paths["chronicle"].parent
    platform_revision = git(platform, "rev-parse", "--verify", "HEAD")
    revisions = {}
    for name, path in paths.items():
        revision = clean_revision(path, name)
        gitlink = git(platform, "ls-tree", platform_revision, "--", name)
        if gitlink != f"160000 commit {revision}\t{name}":
            raise ValueError(f"{name} Gradle checkout differs from the platform gitlink")
        revisions[name] = revision
    # The API composite can resolve its own models project from the environment.
    api_models = (paths["chronicle-api"] / (os.environ.get("CHRONICLE_MODELS_DIR") or "../chronicle-models")).resolve()
    if api_models != paths["chronicle-models"]:
        if clean_revision(api_models, "chronicle-api models") != revisions["chronicle-models"]:
            raise ValueError("chronicle-api models checkout differs from the platform gitlink")
        require_reachable(api_models, revisions["chronicle-models"], "chronicle-api models",
                          {"chronicle-models", "chronicle-models-dev"})
    if clean_revision(platform, platform.name) != platform_revision:
        raise ValueError("Platform source changed during validation")
    require_reachable(platform, platform_revision, "platform",
                      {"chronicle-platform", "chronicle-platform-dev", "methodic", "methodic-dev"})
    for name, path in paths.items():
        require_reachable(path, revisions[name], name, {name, f"{name}-dev"})
    android_tree = git(paths["chronicle"], "rev-parse", "--verify", f"{revisions['chronicle']}^{{tree}}")
    pins = {"platform_commit": platform_revision, "android_commit": revisions["chronicle"], "android_tree": android_tree,
            "api_commit": revisions["chronicle-api"], "models_commit": revisions["chronicle-models"]}
    if not all(re.fullmatch(SHA, value) for value in pins.values()):
        raise ValueError("Expected full Git SHA-1 source pins")
    return pins


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("android", "api", "models"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    try:
        print(json.dumps(source_metadata(args.android, args.api, args.models)))
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        parser.exit(1, f"Play bundle source: {error}\n")


if __name__ == "__main__":
    main()
