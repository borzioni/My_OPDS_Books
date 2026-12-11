"""Prepare checksum-verified Android dependencies for the standalone APK build."""

import hashlib
import io
from pathlib import Path
import sys
from urllib.request import urlopen
import zipfile


ORIGIN = "https://repo.maven.apache.org/maven2/"
ARTIFACTS = (
    ("com/squareup/okhttp3/okhttp-android/5.5.1/okhttp-android-5.5.1.aar",
     "ce00fd7751cf7e4f28ba73a0287b3cc0c62b8b83f038e428592eeef189513ee1"),
    ("com/squareup/okio/okio-jvm/3.18.1/okio-jvm-3.18.1.jar",
     "b97b640557a650d15411f2be29aef558c4e422a83653cb18ba494311dbed18be"),
    ("org/jetbrains/kotlin/kotlin-stdlib/2.1.21/kotlin-stdlib-2.1.21.jar",
     "263bdc679e1f62012db7b091796279b6d71cf36f4797a98ff1ace05835f201c8"),
    ("org/jetbrains/annotations/13.0/annotations-13.0.jar",
     "ace2a10dc8e2d5fd34925ecac03e4988b2c0f851650c94b8cef49ba1bd111478"),
)


def main(output: Path) -> None:
    output.mkdir(parents=True, exist_ok=True)
    for path, digest in ARTIFACTS:
        artifact = output / path.rsplit("/", 1)[1]
        if artifact.is_file():
            contents = artifact.read_bytes()
        else:
            with urlopen(ORIGIN + path, timeout=30) as response:
                contents = response.read()
        if hashlib.sha256(contents).hexdigest() != digest:
            raise SystemExit(f"Checksum mismatch: {artifact.name}")
        if not artifact.is_file():
            artifact.write_bytes(contents)
        if artifact.suffix == ".aar":
            with zipfile.ZipFile(io.BytesIO(contents)) as archive:
                artifact.with_suffix(".pro").write_bytes(archive.read("proguard.txt"))
                artifact = artifact.with_suffix(".jar")
                artifact.write_bytes(archive.read("classes.jar"))
        print(artifact.resolve())


if __name__ == "__main__":
    main(Path(sys.argv[1]))
