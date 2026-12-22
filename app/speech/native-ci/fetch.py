"""Stage only the source files and arm64 libraries needed by the native check."""
from concurrent.futures import ThreadPoolExecutor
from hashlib import file_digest
from pathlib import Path
from subprocess import run
from zipfile import ZipFile
import sys

SOURCES = {
    "speech-core": "soniqo/speech-core/cc2a5a438ea1fbc2cbd14164eed635d6a3835b74",
    "onnxruntime": "microsoft/onnxruntime/8f0278c77bf44b0cc83c098c6c722b92a36ac4b5",
    "utf8proc": "JuliaStrings/utf8proc/d7bf128df773c2a1a7242eb80e51e91a769fc985",
}
AAR = "https://repo.maven.apache.org/maven2/audio/soniqo/speech/0.0.29/speech-0.0.29.aar"
AAR_SHA256 = "6a216af6b48671a29130455ac37c9c93403a04cb291d205d0c2c16f2b4f4b026"
RUNTIMES = ("libLiteRt.so", "libonnxruntime.so", "libc++_shared.so")


def verify(path, expected):
    with path.open("rb") as stream:
        if file_digest(stream, "sha256").hexdigest() != expected:
            raise ValueError(f"SHA-256 mismatch for {path.name}")


def fetch(url, path, digest):
    path.parent.mkdir(parents=True, exist_ok=True)
    run(["curl", "-qfsS", "--max-time", "60", "--retry", "3", "-o", path, url], check=True)
    verify(path, digest)


def stage(root):
    def source(line):
        digest, name = line.split()
        group, rel = name.split("/", 1)
        if ".." in Path(rel).parts or rel.startswith("/"):
            raise ValueError("Invalid source path")
        fetch(f"https://raw.githubusercontent.com/{SOURCES[group]}/{rel}", root / name, digest)

    pins = Path(__file__).with_name("sources.sha256").read_text().splitlines()
    with ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(source, pins))
    aar = root / "speech.aar"
    fetch(AAR, aar, AAR_SHA256)
    # The archive digest covers all members. Never stage the prebuilt bridge as a link input.
    with ZipFile(aar) as archive:
        for name in (*RUNTIMES, "libspeech_android.so"):
            folder = "baseline" if name == "libspeech_android.so" else "lib/arm64-v8a"
            path = root / folder / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(archive.read("jni/arm64-v8a/" + name))
    aar.unlink()
    (root / "include").symlink_to(root / "onnxruntime/include/onnxruntime/core/session")
    print(f"Verified {len(pins)} source files and the speech 0.0.29 AAR")


if __name__ == "__main__":
    stage(Path(sys.argv[1]).resolve())
