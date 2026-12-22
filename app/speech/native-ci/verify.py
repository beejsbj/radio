"""Check the new ELF against the AAR's Android ABI without loading either library."""
from hashlib import sha256
from pathlib import Path
from subprocess import check_output
import re
import sys

from fetch import RUNTIMES

BRIDGE = "libspeech_android.so"
JNI = "Java_audio_soniqo_speech_NativeBridge_"
EXTRA = {JNI + method for method in (
    "nativeEnableSourceBoundSpeech", "nativeInputGeneration", "nativePushSourceBoundAudio"
)}
EVENT = b"event type=%d text_len=%zu audio=%zu stt=%.0fms tts=%.0fms"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_log(data):
    formats = [s for s in data.split(b"\0") if b"event type=" in s]
    require(formats == [EVENT] and b"text='" not in data, "Expected only T-282 event metadata")


def check_elf(report):
    require("ELF64" in report and "little endian" in report and "AArch64" in report
            and re.search(r"Type:\s+DYN\b", report), "Expected arm64-v8a shared object")
    alignments = [int(line.split()[-1], 0) for line in report.splitlines() if line.strip().startswith("LOAD ")]
    require(alignments and min(alignments) >= 16384, "Expected 16 KiB load alignment")
    require(f"Library soname: [{BRIDGE}]" in report and not re.search(r"RPATH|RUNPATH|TEXTREL", report),
            "Unexpected SONAME, runtime path or text relocations")


def needed(report):
    return set(re.findall(r"\(NEEDED\).*?\[(.*?)\]", report))


def symbols(path, flag):
    table = check_output(["nm", "-D", "-P", flag, path], text=True)
    return {line.split()[0].split("@")[0] for line in table.splitlines() if line.strip()}


def check_exports(old, new):
    legacy = {name for name in old if name.startswith(JNI) or name == "JNI_OnLoad"}
    require(legacy and not legacy & EXTRA and legacy | EXTRA <= new,
            "Missing legacy or source-bound JNI exports")


def verify(root):
    baseline = root / "baseline" / BRIDGE
    bridge = root / "build" / BRIDGE
    data = bridge.read_bytes()
    check_log(data)
    report = check_output(["readelf", "-Whld", bridge], text=True)
    check_elf(report)
    previous = check_output(["readelf", "-Wd", baseline], text=True)
    require(set(RUNTIMES) <= needed(report) <= needed(previous), "Unexpected dynamic dependencies")
    check_exports(symbols(baseline, "--defined-only"), symbols(bridge, "--defined-only"))
    imports = symbols(bridge, "--undefined-only")
    # The AAR's libc++ can be older than the NDK's. Check the actual link partners.
    for name, prefixes in {
        "libc++_shared.so": ("_ZNSt", "_ZNKSt", "_ZSt", "_ZTVNSt", "__cxa_throw"),
        "libLiteRt.so": ("LiteRt", "TfLite"),
        "libonnxruntime.so": ("OrtGetApiBase",),
    }.items():
        used = {symbol for symbol in imports if symbol.startswith(prefixes)}
        exports = symbols(root / "lib/arm64-v8a" / name, "--defined-only")
        require(used and used <= exports, f"Unmatched imports for {name}: {sorted(used - exports)}")
    print(f"arm64-v8a ABI and event format verified, SHA-256 {sha256(data).hexdigest()}")


if __name__ == "__main__":
    verify(Path(sys.argv[1]))
