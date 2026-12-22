import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

from fetch import verify
from verify import BRIDGE, EVENT, EXTRA, JNI, check_elf, check_exports, check_log


class BuildTest(unittest.TestCase):
    def test_changed_input(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "source"
            path.write_bytes(b"")
            digest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
            verify(path, digest)
            path.write_bytes(b"x")
            with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                verify(path, digest)

    def test_event_metadata_only(self):
        check_log(EVENT + b"\0")
        for extra in (EVENT, b"event type=%d text=%s", b"text='%.60s'", b"text='%.0s'"):
            with self.assertRaises(ValueError):
                check_log(EVENT + b"\0" + extra)

    def test_android_elf(self):
        report = f"ELF64 little endian AArch64 Type: DYN\nLOAD ... 0x4000\nLibrary soname: [{BRIDGE}]"
        check_elf(report)
        for bad in (report.replace("AArch64", "x86"), report + "\nLOAD ... 0x1000", report + " RPATH"):
            with self.assertRaises(ValueError):
                check_elf(bad)

    def test_all_exports_required(self):
        old = {JNI + "nativeStart", JNI + "nativePushAudio"}
        new = old | EXTRA
        check_exports(old, new)
        for missing in new:
            with self.assertRaises(ValueError):
                check_exports(old, new - {missing})
