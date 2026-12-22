"""D-130: preserve and retrieve the original Actions ZIP without repacking."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from images import require


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def api(endpoint, *, optional=False):
    result = subprocess.run(["gh", "api", endpoint], capture_output=True, text=True)
    if optional and result.returncode == 1 and "(HTTP 404)" in result.stderr:
        return None
    result.check_returncode()
    return json.loads(result.stdout)


def release(repo, tag, asset):
    data = api(f"repos/{repo}/releases/tags/{tag}", optional=True)
    if data is None:
        return None, None
    require(data["prerelease"] and not data["draft"], "Expected a published prerelease")
    entry = next((a for a in data["assets"] if a["name"] == asset), None)
    if entry is None:
        return data, None
    require(entry["state"] == "uploaded", "Incomplete predecessor asset")
    return data, entry


def download(repo, tag, path):
    path.parent.mkdir(exist_ok=True)
    subprocess.run(["gh", "release", "download", tag, "-R", repo,
                    "--pattern", path.name, "--dir", path.parent], check=True)
    return digest(path)


def actions_zip(repo, run, path):
    name = path.stem
    result = api(f"repos/{repo}/actions/runs/{run}/artifacts?name={name}")
    require(result["total_count"] == 1, "Missing or ambiguous governed artifact")
    artifact_id = result["artifacts"][0]["id"]
    artifact = api(f"repos/{repo}/actions/artifacts/{artifact_id}")
    require(artifact["id"] == artifact_id and artifact["name"] == name and not artifact["expired"] and
            str(artifact["workflow_run"]["id"]) == run, "Wrong or expired Actions artifact")
    with path.open("xb") as stream:
        subprocess.run(["gh", "api", f"repos/{repo}/actions/artifacts/{artifact_id}/zip"],
                       stdout=stream, check=True)
    checksum = digest(path)
    require(artifact["digest"] == "sha256:" + checksum, "Actions ZIP digest mismatch")
    return checksum, artifact_id


def publish(repo, run, commit, tag, path, data, entry):
    checksum, artifact_id = actions_zip(repo, run, path)
    with ZipFile(path) as archive:
        manifest = json.loads(archive.read("manifest.json"))
        image = manifest["imageId"]
        require(manifest["schema"] == "ouf.semantic-tested-image.v1" and
                manifest["repository"] == repo and manifest["workflowRunId"] == run and
                manifest["workflowRunAttempt"] == os.environ["SOURCE_ATTEMPT"] and
                manifest["reviewedSourceCommit"] == manifest["testedCommit"] ==
                manifest["imageRevisionLabel"] == commit and
                re.fullmatch(r"sha256:[0-9a-f]{64}", image), "Image provenance mismatch")
        with archive.open("image.tar.gz") as stream:
            require(hashlib.file_digest(stream, "sha256").hexdigest() == manifest["archiveSha256"],
                    "Image archive checksum mismatch")

    readback = path.parent / "readback" / path.name
    if entry:
        require(download(repo, tag, readback) == checksum, "Predecessor SHA-256 collision")
        print("GIA_PRESENTE", tag, checksum)
        return
    if data is None:
        notes = path.parent / "notes.md"
        notes.write_text(f"""Immagine predecessore conservata (D-130).

- commit: {commit}
- run: {run}
- artefatto: {artifact_id} ({path.stem})
- SHA-256 zip: {checksum}
- digest Actions: sha256:{checksum}
- image ID: {image}
""", encoding="utf-8")
        subprocess.run(["gh", "release", "create", tag, "-R", repo, "--target", commit,
                        "--prerelease", "--latest=false", "--title", tag,
                        "--notes-file", notes], check=True)
    else:
        require(data["target_commitish"] == commit and not data["assets"] and
                checksum in data["body"] and f"- run: {run}\n" in data["body"].replace("\r", ""),
                "Conflicting predecessor release")
    # Never overwrite. A later invocation reconciles interrupted uploads by readback.
    subprocess.run(["gh", "release", "upload", tag, path, "-R", repo], check=True)
    require(download(repo, tag, readback) == checksum, "Predecessor readback mismatch")
    print("CONSERVATO", tag, path.name, checksum)


def retrieve(repo, run, tag, path):
    pin = os.getenv("PREDECESSOR_ZIP_SHA256", "")
    event = os.getenv("GITHUB_EVENT_NAME")
    if event == "workflow_dispatch" or (event == "push" and os.getenv("GITHUB_REF") == "refs/heads/main"):
        data, entry = release(repo, tag, path.name)
    else:
        require(pin, "Missing pinned predecessor ZIP checksum")
        extract(path, download(repo, tag, path), pin)
        return
    if entry is None:
        checksum, _ = actions_zip(repo, run, path)
    else:
        checksum = download(repo, tag, path)
        expected = entry.get("digest")
        notes = re.findall(r"(?m)^- SHA-256 zip: ([a-f0-9]{64})\r?$", data["body"] or "")
        require(pin or expected or notes, "Missing predecessor digest")
        if expected:
            require(expected == "sha256:" + checksum, "Release ZIP digest mismatch")
        if notes:
            require(notes == [checksum], "Release notes checksum mismatch")
    extract(path, checksum, pin)


def extract(path, checksum, pin):
    require(not pin or checksum == pin, "Pinned predecessor ZIP mismatch")
    destination = Path("target/predecessor")
    destination.mkdir(parents=True, exist_ok=True)
    with ZipFile(path) as archive:
        for name in ("manifest.json", "image.tar.gz"):
            with archive.open(name) as source, (destination / name).open("wb") as target:
                shutil.copyfileobj(source, target)


def main(mode):
    repo = os.environ["GITHUB_REPOSITORY"]
    if mode == "publish":
        run, commit = os.environ["SOURCE_RUN"], os.environ["SOURCE_SHA"]
    else:
        require(mode == "retrieve", "Expected publish or retrieve")
        run, commit = os.environ["PREDECESSOR_RUN"], os.environ["PREDECESSOR_COMMIT"]
    require(re.fullmatch(r"[1-9][0-9]*", run) and re.fullmatch(r"[a-f0-9]{8,40}", commit),
            "Invalid predecessor pins")
    tag = "predecessor/semantic-" + commit[:7]
    with TemporaryDirectory() as work:
        path = Path(work) / f"semantic-registry-governed-image-{run}.zip"
        if mode == "publish":
            data, entry = release(repo, tag, path.name)
            publish(repo, run, commit, tag, path, data, entry)
        else:
            retrieve(repo, run, tag, path)


if __name__ == "__main__":
    main(sys.argv[1])
