"""Build isolated demo Git objects. No commits or refs in the user's repository."""
import json
import os
import subprocess
from pathlib import Path

root = Path(".run")
repo = root / "policy-repo"
releases = root / "releases"
evidence = root / "evidence"
services = ["order", "payment", "ticket"]


def git(*args, data=None):
    env = dict(os.environ, GIT_AUTHOR_NAME="Lab", GIT_AUTHOR_EMAIL="lab@example.invalid",
               GIT_COMMITTER_NAME="Lab", GIT_COMMITTER_EMAIL="lab@example.invalid",
               GIT_AUTHOR_DATE="2026-01-01T00:00:00Z", GIT_COMMITTER_DATE="2026-01-01T00:00:00Z")
    return subprocess.check_output(["git", *args], text=True, encoding="utf-8", cwd=repo, env=env, input=data).strip()


def build():
    for folder in [repo, releases, evidence, root / "logs"]:
        folder.mkdir(exist_ok=True, parents=True)
    git("init", "-q")
    (root / "samples.jsonl").touch()
    src = Path("lab/Policy.java").read_text(encoding="utf-8")
    versions = {"NORMAL": src, "F1": src.replace("1200", "200"),
                "F2": src.replace("return false;", "return true;"),
                "F3": src.replace(' || channel.equals("APP")', '')}
    assert len(set(versions.values())) == 4
    ids = {}
    for name, content in versions.items():
        (repo / "Policy.java").write_text(content, encoding="utf-8", newline="\n")
        git("add", "Policy.java")
        args = ["-p", ids["NORMAL"]] if ids else []
        sha = git("commit-tree", git("write-tree"), *args, "-m", "Update policy")
        git("update-ref", "refs/heads/r-" + sha[:12], sha)
        ids[name] = sha
        path = releases / sha
        path.mkdir(exist_ok=True)
        subprocess.run(["javac", "--release", "21", "-d", path, repo / "Policy.java"], check=True)
        delta = git("diff", "-U2", ids["NORMAL"], sha, "--", "Policy.java")
        (evidence / (sha + ".json")).write_text(json.dumps(dict(base=ids["NORMAL"], sha=sha, diff=delta)), encoding="utf-8", newline="\n")
    (root / "versions.json").write_text(json.dumps(ids), encoding="utf-8", newline="\n")
    deploy("NORMAL")


def deploy(case):
    ids = json.loads((root / "versions.json").read_text(encoding="utf-8"))
    targets = {s: ids["NORMAL"] for s in services}
    if case in ("F1", "K1", "F3"):
        targets["order"] = ids["F1" if case == "K1" else case]
    if case == "F2":
        targets["ticket"] = ids[case]
    for service, sha in targets.items():
        if (releases / service).exists() and (releases / service).read_text(encoding="utf-8") == sha:
            continue
        temp = releases / (service + ".next")
        temp.write_text(sha, encoding="utf-8", newline="\n")
        temp.replace(releases / service)
    return targets


if __name__ == "__main__":
    build()
