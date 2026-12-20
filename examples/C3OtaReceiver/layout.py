"""Write a Workbench layout for the private PlatformIO build of this receiver."""
import hashlib
import json
from pathlib import Path
import struct


def manifest(image, table):
    # Restrict this helper to this example's compiled partitions.csv and C3 app.
    expected = [(1, 2, 0x9000, 0x5000), (1, 0, 0xE000, 0x2000),
                (0, 0x10, 0x10000, 0x1D0000), (0, 0x11, 0x1E0000, 0x1D0000),
                (1, 0x82, 0x3B0000, 0x50000)]
    if len(table) not in (3072, 4096):
        raise ValueError("Invalid partition table size")
    for i, row in enumerate(expected):
        if struct.unpack_from("<HBBII", table, 32 * i) != (0x50AA, *row):
            raise ValueError("Unexpected partition layout")
    entries = table[:32 * len(expected)]
    marker = b"\xeb\xeb" + b"\xff" * 14 + hashlib.md5(entries).digest()
    if table != (entries + marker).ljust(len(table), b"\xff"):
        raise ValueError("Invalid partition checksum or padding")
    if not (64 <= len(image) <= 0x1D0000 and image[0] == 0xE9 and image[12:14] == b"\x05\x00"
            and image[32:36] == b"\x32\x54\xcd\xab" and image[23] == 1
            and hashlib.sha256(image[:-32]).digest() == image[-32:]):
        raise ValueError("Expected a valid C3 application built with this project")
    return {"image_sha256": hashlib.sha256(image).hexdigest(),
            "partition_entries_sha256": hashlib.sha256(entries).hexdigest(),
            "flash_bytes": 4194304, "allowed_offsets": ["0x10000", "0x1e0000"]}


if __name__ == "__main__":
    build = Path(__file__).resolve().parent / ".pio" / "build" / "c3"
    layout = manifest((build / "firmware.bin").read_bytes(), (build / "partitions.bin").read_bytes())
    (build / "layout.json").write_text(json.dumps(layout, indent=2) + "\n", encoding="ascii")
    print("Wrote .pio/build/c3/layout.json for this local firmware.bin")
