"""Exercise the gh command boundary without credentials or network."""
from contextlib import chdir
import hashlib
from io import BytesIO
import json
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import predecessor

ROOT = Path(__file__).resolve().parents[2]
SHA = "abcdef1" + "0" * 33
TAG = "predecessor/semantic-abcdef1"
NAME = "semantic-registry-governed-image-42"
REPO = "example/semantic"


class PredecessorTest(unittest.TestCase):
    def setUp(self):
        self.enterContext(chdir(self.enterContext(TemporaryDirectory())))
        self.enterContext(patch.dict(os.environ, dict(
            GITHUB_EVENT_NAME="push", GITHUB_REF="refs/heads/main",
            GITHUB_REPOSITORY=REPO, SOURCE_RUN="42", SOURCE_SHA=SHA, SOURCE_ATTEMPT="1",
            PREDECESSOR_RUN="42", PREDECESSOR_COMMIT=SHA, PREDECESSOR_ZIP_SHA256="")))
        self.enterContext(patch.object(subprocess, "run", self.gh))
        buf = BytesIO()
        with ZipFile(buf, "w") as archive:
            archive.writestr("image.tar.gz", b"image")
            archive.writestr("manifest.json", json.dumps(dict(
                schema="ouf.semantic-tested-image.v1", repository=REPO, workflowRunId="42",
                workflowRunAttempt="1", testedCommit=SHA, reviewedSourceCommit=SHA,
                imageRevisionLabel=SHA, imageId="sha256:" + "1"*64,
                archiveSha256=hashlib.sha256(b"image").hexdigest())))
        self.raw = buf.getvalue()
        self.checksum = hashlib.sha256(self.raw).hexdigest()
        self.artifact = dict(id=88, name=NAME, expired=False, workflow_run={"id": 42},
                             digest="sha256:" + self.checksum)
        self.data = None
        self.asset = None
        self.corrupt = False
        self.status = 404
        self.calls = []

    def gh(self, args, **kwargs):
        self.assertEqual(args[0], "gh")
        command = args[2]
        self.calls.append(command)
        if args[1] == "api":
            if command == f"repos/{REPO}/releases/tags/{TAG}":
                if self.data is None:
                    return subprocess.CompletedProcess(args, 1, "", f"gh: error (HTTP {self.status})")
                result = self.data
            elif command == f"repos/{REPO}/actions/runs/42/artifacts?name={NAME}":
                result = dict(total_count=1, artifacts=[{"id": 88}])
            elif command == f"repos/{REPO}/actions/artifacts/88":
                result = self.artifact
            elif command == f"repos/{REPO}/actions/artifacts/88/zip":
                kwargs["stdout"].write(self.raw)
                return subprocess.CompletedProcess(args, 0)
            else:
                self.fail(args)
            return subprocess.CompletedProcess(args, 0, json.dumps(result))
        self.assertEqual(args[1], "release")
        self.assertEqual(args[3], TAG)
        self.assertEqual(args[args.index("-R")+1], REPO)
        if command == "create":
            self.assertIsNone(self.data)
            self.assertIn("--latest=false", args)
            self.assertIn("--prerelease", args)
            self.assertEqual(args[args.index("--target")+1], SHA)
            notes = args[args.index("--notes-file")+1].read_text()
            self.assertIn(self.checksum, notes)
            self.data = dict(prerelease=True, draft=False, assets=[], body=notes, target_commitish=SHA)
        elif command == "upload":
            self.assertNotIn("--clobber", args)
            self.assertEqual(args[4].name, NAME + ".zip")
            self.asset = args[4].read_bytes()
            self.data["assets"].append(dict(name=NAME + ".zip", state="uploaded"))
        elif command == "download":
            if self.asset is None:
                raise subprocess.CalledProcessError(1, args)
            filename = args[args.index("--pattern")+1]
            (args[args.index("--dir")+1] / filename).write_bytes(b"bad" if self.corrupt else self.asset)
        else:
            self.fail(args)
        return subprocess.CompletedProcess(args, 0)

    def test_exact_zip_readback_and_idempotence(self):
        predecessor.main("publish")
        self.assertEqual(self.raw, self.asset)
        self.assertEqual(self.calls[-3:], ["create", "upload", "download"])
        predecessor.main("publish")
        self.assertEqual(self.calls.count("upload"), 1)
        self.assertEqual(self.calls.count("download"), 2)

    def test_collision(self):
        predecessor.main("publish")
        self.asset = b"other"
        with self.assertRaisesRegex(SystemExit, "collision"):
            predecessor.main("publish")
        self.assertEqual(self.calls.count("upload"), 1)

    def test_wrong_digest_or_identity(self):
        for field, value in [("digest", "sha256:" + "0"*64), ("expired", True),
                             ("workflow_run", {"id": 43}), ("name", "candidate")]:
            with patch.dict(self.artifact, {field: value}), self.assertRaises(SystemExit):
                predecessor.main("publish")
        self.assertIsNone(self.data)

    def test_readback_failure_then_reconcile(self):
        self.corrupt = True
        with self.assertRaisesRegex(SystemExit, "readback"):
            predecessor.main("publish")
        self.corrupt = False
        predecessor.main("publish")
        self.assertEqual(self.calls.count("upload"), 1)

    def test_release_without_actions_and_no_integrity_fallback(self):
        predecessor.main("publish")
        self.calls.clear()
        predecessor.main("retrieve")
        self.assertEqual(Path("target/predecessor/image.tar.gz").read_bytes(), b"image")
        self.corrupt = True
        with self.assertRaisesRegex(SystemExit, "checksum"):
            predecessor.main("retrieve")
        self.assertFalse(any("/actions/" in c for c in self.calls))

    def test_pr_requires_direct_pinned_download(self):
        os.environ.update(GITHUB_EVENT_NAME="pull_request", PREDECESSOR_ZIP_SHA256=self.checksum)
        with self.assertRaises(subprocess.CalledProcessError):
            predecessor.main("retrieve")
        self.asset = b"bad"
        with self.assertRaisesRegex(SystemExit, "Pinned"):
            predecessor.main("retrieve")
        self.assertFalse(Path("target/predecessor").exists())
        self.asset = self.raw
        predecessor.main("retrieve")
        self.assertEqual(self.calls, ["download"] * 3)
        self.assertEqual(Path("target/predecessor/image.tar.gz").read_bytes(), b"image")

    def test_dispatch_allows_fallback_off_main(self):
        os.environ.update(GITHUB_EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/topic")
        predecessor.main("retrieve")
        self.assertTrue(self.calls[-1].endswith("/88/zip"))

    def test_main_only_absence_allows_fallback(self):
        self.status = 403
        with self.assertRaises(subprocess.CalledProcessError):
            predecessor.main("retrieve")
        self.assertEqual(len(self.calls), 1)
        self.status = 404
        predecessor.main("retrieve")
        self.assertEqual(Path("target/predecessor/image.tar.gz").read_bytes(), b"image")
        os.environ["PREDECESSOR_ZIP_SHA256"] = "0"*64
        with self.assertRaisesRegex(SystemExit, "Pinned"):
            predecessor.main("retrieve")

    def test_missing_asset_and_interrupted_publication(self):
        predecessor.main("publish")
        self.data["assets"].clear()
        predecessor.main("retrieve")
        self.assertTrue(self.calls[-1].endswith("/88/zip"))
        predecessor.main("publish")
        self.assertEqual(self.calls.count("create"), 1)
        self.assertEqual(self.calls[-2:], ["upload", "download"])

    def test_workflow_contract(self):
        workflows = ROOT / ".github/workflows"
        producer = (workflows / "module-ci.yml").read_text()
        workflow = (workflows / "publish-predecessor.yml").read_text()
        self.assertIn('workflows: ["' + producer.splitlines()[0].removeprefix("name: ") + '"]', workflow)
        self.assertIn("github.ref == 'refs/heads/main'", producer)
        self.assertIn("semantic-registry-governed-image-${{ github.run_id }}", producer)
        self.assertIn("predecessor.py retrieve", producer)
        for text in ("branches: [main]", "types: [completed]", "conclusion == 'success'",
                     "head_repository.full_name == github.repository", "runs-on: ubuntu-24.04",
                     "permissions: {}", "      actions: read\n      contents: write",
                     "predecessor.py publish"):
            self.assertIn(text, workflow)
        self.assertRegex(workflow, r"actions/checkout@[a-f0-9]{40}\n")
        self.assertNotIn("self-hosted", workflow)


if __name__ == "__main__":
    unittest.main()
