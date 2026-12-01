#!/usr/bin/env python3
"""Prepare an unsigned, hashed offline image package; never applies to a host."""
import argparse, hashlib, json, pathlib, re, subprocess

def run(*args):
    return subprocess.check_output(args, text=True).strip()

def write_json(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n")

def with_maven_cache(original):
    # The pinned source predates the CI cache stages. Record the additions in
    # Dockerfile.resolved while leaving the checked-out source and its bases intact.
    maven_stage = "FROM maven:3.9.11-eclipse-temurin-21 AS build\n"
    pom_copy = "COPY pom.xml ./\n"
    runtime_stage = "FROM eclipse-temurin:21-jre\n"
    if not original.startswith(maven_stage) or any(
        original.count(anchor) != 1 for anchor in (pom_copy, runtime_stage)
    ):
        raise SystemExit("MAVEN_CACHE_RECIPE_REQUIRES_REVIEW")
    options = (
        "-Daether.connector.http.retryHandler.count=5 "
        "-Daether.connector.http.retryHandler.interval=5000 "
        "-Daether.connector.http.retryHandler.intervalMax=3600000 "
        "-Daether.connector.http.retryHandler.serviceUnavailable=429,503"
    )
    return (
        "FROM scratch AS maven-repository\n"
        + original.replace(
            pom_copy,
            f'ENV MAVEN_OPTS="$MAVEN_OPTS {options}"\n'
            "COPY --from=maven-repository / /root/.m2/repository/\n"
            + pom_copy,
        ).replace(
            runtime_stage,
            "FROM scratch AS maven-repository-export\n"
            "COPY --from=build /root/.m2/repository/ /\n\n"
            + runtime_stage,
        )
    )

def main():
    p = argparse.ArgumentParser()
    p.add_argument("phase", choices=["build", "export"])
    p.add_argument("--source", required=True)
    p.add_argument("--commit", required=True)
    p.add_argument("--module", required=True, choices=["semantic", "ingestion", "udp"])
    p.add_argument("--output", required=True)
    p.add_argument("--cache-maven", action="store_true")
    a = p.parse_args()
    source = pathlib.Path(a.source).resolve()
    output = pathlib.Path(a.output).resolve()
    output.mkdir(parents=True, exist_ok=True)
    if not re.fullmatch(r"[0-9a-f]{40}", a.commit):
        raise SystemExit("EXACT_SOURCE_COMMIT_REQUIRED")
    if run("git", "-C", str(source), "rev-parse", "HEAD") != a.commit:
        raise SystemExit("SOURCE_COMMIT_MISMATCH")
    if run("git", "-C", str(source), "status", "--porcelain"):
        raise SystemExit("DIRTY_SOURCE_DENIED")
    tag = "ouf-cohort-" + a.module + ":" + a.commit
    record_path = output / "package-record.json"
    if a.phase == "build":
        original = (source / "Dockerfile").read_text()
        if a.cache_maven:
            original = with_maven_cache(original)
        stages, bases, lines = set(), [], []
        for line in original.splitlines():
            if line.upper().startswith("FROM "):
                fields = line.split()
                if len(fields) not in (2, 4) or (len(fields) == 4 and fields[2].upper() != "AS"):
                    raise SystemExit("UNSUPPORTED_FROM_REQUIRES_REVIEW")
                ref = fields[1]
                if ref not in stages and ref != "scratch":
                    subprocess.run(["docker", "pull", ref], check=True)
                    data = json.loads(run("docker", "image", "inspect", ref))[0]
                    digests = data.get("RepoDigests", [])
                    if len(digests) != 1 or not re.search(r"@sha256:[0-9a-f]{64}$", digests[0]):
                        raise SystemExit("UNAMBIGUOUS_BASE_DIGEST_REQUIRED")
                    bases.append({"requested": ref, "resolved": digests[0], "imageId": data["Id"]})
                    fields[1] = digests[0]
                if len(fields) == 4:
                    stages.add(fields[3])
                line = " ".join(fields)
            lines.append(line)
        frozen = output / "Dockerfile.resolved"
        frozen.write_text("\n".join(lines) + "\n")
        build_options = ["--label", "org.opencontainers.image.revision=" + a.commit, "-t", tag]
        if a.cache_maven:
            cache_builder = pathlib.Path(__file__).with_name("ci-docker-maven.sh")
            build_command = ["bash", str(cache_builder), str(frozen), str(source), *build_options]
        else:
            build_command = ["docker", "build", "-f", str(frozen), *build_options, str(source)]
        subprocess.run(build_command, check=True)
        image = json.loads(run("docker", "image", "inspect", tag))[0]
        if image["Config"].get("User") in ("", "0", "0:0", "root"):
            raise SystemExit("NON_ROOT_IMAGE_REQUIRED")
        write_json(record_path, {"schema": "ouf.unsigned-offline-candidate-package.v1",
                   "module": a.module, "sourceCommit": a.commit, "imageId": image["Id"],
                   "runtimeUser": image["Config"]["User"], "imageTag": tag,
                   "baseImages": bases, "notReleaseAcceptance": True,
                   "signatureIssued": False, "targetApplyAuthorized": False,
                   "vpsOperations": 0, "futureBuildByteReproducibilityProven": False})
    else:
        record = json.loads(record_path.read_text())
        if record["sourceCommit"] != a.commit or record["module"] != a.module:
            raise SystemExit("PACKAGE_RECORD_BINDING_MISMATCH")
        if run("docker", "image", "inspect", "--format", "{{.Id}}", tag) != record["imageId"]:
            raise SystemExit("IMAGE_CHANGED_AFTER_SCAN")
        scan = json.loads((output / "trivy-image.json").read_text())
        if scan.get("Metadata", {}).get("ImageID") != record["imageId"]:
            raise SystemExit("SCAN_IMAGE_BINDING_MISMATCH")
        rejected = [v for r in scan.get("Results", []) for v in r.get("Vulnerabilities", [])
                    if v.get("Severity") in ("HIGH", "CRITICAL", "UNKNOWN")]
        if rejected:
            raise SystemExit("IMAGE_VULNERABILITY_GATE_BLOCKED")
        subprocess.run(["docker", "save", "-o", str(output / "image.docker.tar"), tag], check=True)
        subprocess.run(["git", "-C", str(source), "archive", "--format=tar",
                        "-o", str(output / "source.tar"), a.commit], check=True)
        cid = run("docker", "create", tag)
        try:
            jar = "/app/application.jar" if a.module == "semantic" else "/app/app.jar"
            subprocess.run(["docker", "cp", cid + ":" + jar, str(output / "application.jar")], check=True)
        finally:
            subprocess.run(["docker", "rm", cid], check=True)
        inventory = []
        raw = subprocess.check_output(["git", "-C", str(source), "ls-tree", "-rz", a.commit])
        for entry in raw.split(b"\0"):
            if not entry:
                continue
            metadata, path = entry.split(b"\t", 1)
            mode, kind, blob = metadata.decode().split()
            inventory.append({"path": path.decode(), "mode": mode, "type": kind, "sha": blob})
        write_json(output / "source-inventory.json", {"truncated": False, "tree": inventory})
        record["imageScanGate"] = "PASS_HIGH_CRITICAL_UNKNOWN_INCLUDING_UNFIXED"
        record["artifactFormat"] = "DOCKER_SAVE_OFFLINE_ARCHIVE_NOT_HOST_OCI_DECLARATION"
        write_json(record_path, record)
        files = sorted(x for x in output.rglob("*") if x.is_file() and x.name != "SHA256SUMS")
        hashes = []
        for path in files:
            h = hashlib.sha256()
            with path.open("rb") as f:
                for chunk in iter(lambda: f.read(1024 * 1024), b""):
                    h.update(chunk)
            hashes.append(h.hexdigest() + "  " + str(path.relative_to(output)))
        (output / "SHA256SUMS").write_text("\n".join(hashes) + "\n")

if __name__ == "__main__":
    main()

