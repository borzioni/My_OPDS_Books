"""Archive OPDS sources and publish GitHub releases from a verified source commit."""
import argparse
from pathlib import Path
import re
import shutil
import subprocess
from zipfile import ZIP_DEFLATED, ZipFile

ROOT = Path(__file__).resolve().parent
REPO = "borzioni/My_OPDS_Books"
PROJECT_FILES = ("app/build.gradle", "settings.gradle", "build-apk.ps1",
                 "fetch-build-dependencies.py", "publish-github-release.py")
SOURCE_SUFFIXES = {".java", ".xml", ".png"}


def source_files():
    files = [ROOT / name for name in PROJECT_FILES]
    files.extend(p for p in (ROOT / "app/src/main").rglob("*")
                 if p.is_file() and p.suffix.lower() in SOURCE_SUFFIXES)
    return sorted(files)


def version_of(config):
    name = re.search(rb"(?m)^\s*versionName\s+'([0-9.]+)'\s*$", config)
    code = re.search(rb"(?m)^\s*versionCode\s+(\d+)\s*$", config)
    if not name or not code:
        raise SystemExit("Build version is missing from app/build.gradle")
    return f"{name[1].decode()}-{code[1].decode()}"


def archive_sources(version, archive):
    if version != version_of((ROOT / "app/build.gradle").read_bytes()):
        raise SystemExit("The working source version differs from the requested APK")
    contents = {p.relative_to(ROOT).as_posix(): p.read_bytes() for p in source_files()}
    if archive.exists():
        if read_archive(archive) != contents:
            raise SystemExit("An archive with different contents already exists")
        return
    with ZipFile(archive, "x", ZIP_DEFLATED) as output:
        for name, content in contents.items():
            output.writestr(name, content)


def read_archive(path):
    with ZipFile(path) as archive:
        return {name: archive.read(name) for name in archive.namelist()}


def run(*args, cwd=None, capture=False):
    return subprocess.run(args, cwd=cwd, check=True, capture_output=capture).stdout


def publish(version, apk, archive, checkout):
    # Fetch the already published main branch so GitHub can tag this exact commit.
    run("git", "fetch", f"https://github.com/{REPO}.git", "refs/heads/main", cwd=checkout)
    commit = run("git", "rev-parse", "FETCH_HEAD", cwd=checkout, capture=True).decode().strip()
    archived = read_archive(archive)
    if version_of(archived["app/build.gradle"]) != version:
        raise SystemExit("Source archive version does not match the release")
    tracked_sources = run("git", "ls-tree", "-r", "--name-only", commit, "--", "app/src/main",
                          cwd=checkout, capture=True).decode().splitlines()
    if set(tracked_sources) != {name for name in archived if name.startswith("app/src/main/")}:
        raise SystemExit("The GitHub source tree does not match the source archive")
    for name, content in archived.items():
        committed = run("git", "show", f"{commit}:{name}", cwd=checkout, capture=True)
        if committed.replace(b"\r\n", b"\n") != content.replace(b"\r\n", b"\n") or (
                Path(name).suffix.lower() == ".png" and committed != content):
            raise SystemExit(f"The GitHub commit differs from the build source: {name}")
    tag = f"refs/tags/{version}"
    refs = run("git", "ls-remote", f"https://github.com/{REPO}.git", tag, tag+"^{}",
               cwd=checkout, capture=True).decode().splitlines()
    tags = dict((ref, sha) for sha, ref in (line.split() for line in refs))
    if tags and tags.get(tag+"^{}", tags.get(tag)) != commit:
        raise SystemExit("The release tag already points to a different commit")
    run("gh", "release", "create", version, str(apk), str(archive), "--repo", REPO,
        "--target", commit, "--title", version, "--generate-notes")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version", help="Build and release version, e.g. 4.0.0-284")
    options = parser.add_mutually_exclusive_group()
    options.add_argument("--attach", action="store_true", help="Attach sources to an existing release")
    options.add_argument("--publish", type=Path, metavar="CHECKOUT",
                         help="Publish from GitHub main after committing and pushing matching sources")
    args = parser.parse_args()
    version = args.version
    if not re.fullmatch(r"\d+\.\d+\.\d+-[1-9]\d*", version):
        parser.error("Expected a version in the form 4.0.0-284")
    apk = ROOT / "build" / f"My_OPDS_Books_{version}.apk"
    archive = apk.with_name(apk.stem + "_sources.zip")
    if not apk.is_file():
        parser.error(f"APK is missing: {apk}")
    if not archive.exists() or not (args.attach or args.publish):
        archive_sources(version, archive)
    print(archive, flush=True)
    if args.attach or args.publish:
        if not shutil.which("gh"):
            parser.error("GitHub CLI (gh) with repository write access is required")
    if args.attach:
        if version_of(read_archive(archive)["app/build.gradle"]) != version:
            raise SystemExit("Source archive version does not match the release")
        run("gh", "release", "upload", version, str(archive), "--repo", REPO)
    if args.publish:
        publish(version, apk, archive, args.publish)


if __name__ == "__main__":
    main()
