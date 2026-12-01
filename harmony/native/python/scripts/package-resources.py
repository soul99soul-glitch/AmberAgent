#!/usr/bin/env python3
"""Package the complete bundled stdlib for CPython zipimport with system zlib."""
from pathlib import Path
import zipfile
root = Path(__file__).resolve().parents[1]
source = root / 'build/sources/Python-3.14.7/Lib'
target = root.parents[1] / 'entry/src/main/resources/rawfile/python/python314.zip'
excluded = {'test', 'tests', '__pycache__', 'idlelib', 'turtledemo', 'ensurepip', 'tkinter'}


def write_entry(archive, name, path):
    entry = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
    entry.external_attr = 0o644 << 16
    archive.writestr(entry, path.read_bytes(), compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)


with zipfile.ZipFile(target, 'w') as archive:
    write_entry(archive, 'LICENSE.txt', source.parent / 'LICENSE')
    for path in sorted(source.rglob('*.py')):
        relative = path.relative_to(source)
        if any(part in excluded for part in relative.parts):
            continue
        write_entry(archive, relative.as_posix(), path)
