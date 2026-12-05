#!/usr/bin/env python3
"""Fail when R8 renamed a supertype of a class Moshi reads by reflection, in a release APK or AAB.

Moshi's KotlinJsonAdapterFactory builds each class's description with kotlin-reflect, which resolves the whole
supertype hierarchy by the source names in kotlin.Metadata. A kept DTO whose supertype R8 renamed (a sealed
interface such as SourceSetting) fails at runtime with "Incomplete hierarchy for class X, unresolved classes [...]",
so the release app cannot build the adapter at all (2026-12-03: the open release could not read the enrollment
preview because AndroidSourceSetting's supertype SourceSetting was renamed). Field names and field types are
checked by verify-wire-dto-names.sh from the mapping; supertypes are only in the dex, so this reads the dex.

Usage: verify-reflective-supertypes.py <release.aab|release.apk> <mapping.txt> <class> [<class> ...]
"""

import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile


def parse_dump(text):
    """Class descriptor -> [superclass and interface descriptors], from plain dexdump output."""
    hierarchy, current, interfaces = {}, None, False
    for line in text.splitlines():
        match = re.match(r"\s+Class descriptor\s+: '([^']+)'", line)
        if match:
            current, interfaces = match[1], False
            hierarchy[current] = []
            continue
        if current is None:
            continue
        match = re.match(r"\s+Superclass\s+: '([^']+)'", line)
        if match:
            hierarchy[current].append(match[1])
            continue
        if re.match(r'\s+Interfaces\s+-', line):
            interfaces = True
            continue
        match = re.match(r"\s+#\d+\s+: '([^']+)'", line)
        if interfaces and match:
            hierarchy[current].append(match[1])
            continue
        if re.match(r'\s+\S.*-$', line):
            interfaces = False
    return hierarchy


def descriptor(name):
    return 'L' + name.replace('.', '/') + ';'


def renamed_classes(mapping_text):
    """Obfuscated descriptor -> original class name, for every class R8 renamed."""
    renamed = {}
    for original, obfuscated in re.findall(r'^(\S+) -> (\S+):$', mapping_text, re.MULTILINE):
        if original != obfuscated:
            renamed[descriptor(obfuscated)] = original
    return renamed


def check(hierarchy, renamed, classes, mapping_text):
    """Returns (problems, checked): each kept class's supertypes, transitively, must keep their source names."""
    present = dict(re.findall(r'^(\S+) -> (\S+):$', mapping_text, re.MULTILINE))
    problems, checked = [], 0
    for cls in classes:
        start = descriptor(present.get(cls, cls))
        if start not in hierarchy:
            continue  # shrunk out of this flavour
        checked += 1
        seen, pending = set(), list(hierarchy[start])
        while pending:
            supertype = pending.pop()
            if supertype in seen:
                continue
            seen.add(supertype)
            if supertype in renamed:
                problems.append(f'{cls}: supertype {renamed[supertype]} renamed by R8 to '
                                f'{supertype[1:-1].replace("/", ".")}')
            pending.extend(hierarchy.get(supertype, []))
    return problems, checked


def dump_artifact(artifact):
    sdk = Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT') or Path.home() / '.local/android-sdk')
    dexdumps = sorted(sdk.glob('build-tools/*/dexdump'))
    if not dexdumps:
        raise ValueError(f'No build-tools dexdump under {sdk}')
    text = []
    with tempfile.TemporaryDirectory(prefix='reflective-supertypes-') as directory, zipfile.ZipFile(artifact) as archive:
        work = Path(directory)
        dex_entries = [name for name in archive.namelist() if re.fullmatch(r'(?:[^/]+/dex/)?classes\d*\.dex', name)]
        if not dex_entries:
            raise ValueError('Release artifact contains no dex files')
        for index, name in enumerate(dex_entries):
            dex = work / f'{index}.dex'
            dex.write_bytes(archive.read(name))
            result = subprocess.run([str(dexdumps[-1]), str(dex)], capture_output=True, check=True)
            text.append(result.stdout.decode('utf-8', errors='backslashreplace'))
    return '\n'.join(text)


def main():
    if len(sys.argv) < 4:
        raise SystemExit(__doc__)
    artifact, mapping, classes = Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3:]
    mapping_text = mapping.read_text()
    problems, checked = check(parse_dump(dump_artifact(artifact)), renamed_classes(mapping_text), classes, mapping_text)
    if problems:
        print('ERROR: reflective wire classes have supertypes renamed by R8 (kotlin-reflect cannot resolve them):',
              file=sys.stderr)
        print('\n'.join(problems), file=sys.stderr)
        sys.exit(1)
    if not checked:
        raise SystemExit('ERROR: none of the reflective wire classes is in the release dex')
    print(f'OK: {checked} reflective wire classes keep every supertype name in {artifact}')


if __name__ == '__main__':
    main()
