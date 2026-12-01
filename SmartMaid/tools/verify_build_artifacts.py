"""Verify a fresh SmartMaid build (or an evidence copy) using only Python stdlib."""
import argparse
import hashlib
import json
from pathlib import Path
import sys
from xml.etree import ElementTree
from zipfile import BadZipFile, ZipFile

PAL_FLOORS = {'26.2': '1.2.6', '26.3': '1.2.7'}
# A single passing report must not make an otherwise empty test run look green.
default_min_suites = 20
default_min_tests = 100
DEFAULT_REQUIRED_SUITES = frozenset({
    'com.oyxdsg.smartmaid.data.MaidDataFilesTest',
    'com.oyxdsg.smartmaid.data.MaidSnapshotBudgetTest',
    'com.oyxdsg.smartmaid.data.MaidSnapshotRetentionTest',
    'com.oyxdsg.smartmaid.entity.ai.bridge.MaidBridgeInputTest',
    'com.oyxdsg.smartmaid.entity.ai.maidtask.MaidTaskManagerLifecycleTest',
    'com.oyxdsg.smartmaid.entity.ai.maidtask.MaidTaskManagerRepeatTest',
    'com.oyxdsg.smartmaid.network.MaidMenuPolicyTest',
})


def _contains_placeholder(value):
    if isinstance(value, str):
        return '${' in value
    if isinstance(value, dict):
        return any(_contains_placeholder(key) or _contains_placeholder(item)
                   for key, item in value.items())
    if isinstance(value, list):
        return any(_contains_placeholder(item) for item in value)
    return False


def verify_jars(root, series):
    jars = sorted((root / 'libs').glob('smartmaid-*.jar'))
    binaries = [jar for jar in jars if not jar.name.endswith('-sources.jar')]
    sources = [jar for jar in jars if jar.name.endswith('-sources.jar')]
    if (len(binaries) != 1 or len(sources) != 1
            or sources[0].name != f'{binaries[0].stem}-sources.jar'):
        raise ValueError(f'Expected one matching binary/source JAR pair in {root / "libs"}: {jars}')
    binary, source = binaries[0], sources[0]
    with ZipFile(source) as archive:
        if not any(name.endswith(('.kt', '.java')) for name in archive.namelist()):
            raise ValueError(f'No source files in {source}')
    with ZipFile(binary) as archive:
        if archive.namelist().count('fabric.mod.json') != 1:
            raise ValueError(f'Expected exactly one fabric.mod.json in {binary}')
        metadata = json.loads(archive.read('fabric.mod.json'))
    if _contains_placeholder(metadata):
        raise ValueError(f'Unresolved placeholder in fabric.mod.json: {binary}')
    if (not isinstance(metadata, dict) or metadata.get('id') != 'smartmaid'
            or metadata.get('version') != binary.stem.removeprefix('smartmaid-')
            or '${' in binary.name):
        raise ValueError(f'Invalid SmartMaid id/version in {binary}: {metadata!r}')
    expected = {
        'minecraft': f'~{series}',
        'fabricloader': '>=0.19.5',
        'java': '>=25',
        'fabric-api': f'>=0.161.0+{series}',
        'player_animation_library': f'>={PAL_FLOORS[series]}',
        'fabric-language-kotlin': '>=1.14.2+kotlin.2.4.21',
    }
    depends = metadata.get('depends')
    if not isinstance(depends, dict):
        raise ValueError(f'Missing fabric.mod.json depends in {binary}')
    for name, value in expected.items():
        if depends.get(name) != value:
            raise ValueError(f'{binary.name}: {name} expected {value!r}, got {depends.get(name)!r}')
    return jars, {'version': metadata['version'], 'depends': depends}


def verify_junit(root, min_suites=default_min_suites, min_tests=default_min_tests,
                 required_suites=DEFAULT_REQUIRED_SUITES):
    directory = root / 'test-results' / 'test'
    files = sorted(directory.glob('TEST-*.xml'))
    if not files:
        raise ValueError(f'No JUnit XML in {directory}')
    cases = []
    present_suites = set()
    for path in files:
        try:
            suite = ElementTree.parse(path).getroot()
            counts = {name: int(suite.attrib[name]) for name in ('tests', 'failures', 'errors', 'skipped')}
        except (KeyError, ValueError, ElementTree.ParseError) as exc:
            raise ValueError(f'Invalid JUnit report {path}: {exc}') from exc
        entries = suite.findall('testcase')
        if suite.tag != 'testsuite' or not entries or counts['tests'] != len(entries):
            raise ValueError(f'Empty or inconsistent JUnit report {path}: {counts}; {len(entries)} cases')
        if any(counts[name] != 0 for name in ('failures', 'errors', 'skipped')):
            raise ValueError(f'Nonpassing JUnit report {path}: {counts}')
        for case in entries:
            classname, name = case.get('classname'), case.get('name')
            if (not classname or not name
                    or any(case.find(outcome) is not None for outcome in ('failure', 'error', 'skipped'))):
                raise ValueError(f'Invalid or nonpassing JUnit case in {path}: {classname}#{name}')
            present_suites.add(classname)
            cases.append(f'{classname}#{name}')
    missing_suites = sorted(set(required_suites) - present_suites)
    if missing_suites:
        raise ValueError(f'Required JUnit suites missing: {missing_suites}')
    if len(files) < min_suites or len(cases) < min_tests:
        raise ValueError(
            f'JUnit coverage too small: {len(files)} suites, {len(cases)} tests; '
            f'expected at least {min_suites} suites and {min_tests} tests')
    return {'suites': len(files), 'tests': len(cases), 'failures': 0, 'errors': 0,
            'skipped': 0, 'cases': sorted(cases)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('series', choices=PAL_FLOORS)
    parser.add_argument('--build-dir', type=Path, default=Path('build'))
    parser.add_argument('--checksum-file', type=Path, help='Write SHA-256 sums, with paths relative to --build-dir')
    parser.add_argument('--min-suites', type=int, default=default_min_suites,
                        help=f'Minimum distinct JUnit suites (default {default_min_suites})')
    parser.add_argument('--min-tests', type=int, default=default_min_tests,
                        help=f'Minimum JUnit cases (default {default_min_tests})')
    parser.add_argument('--required-suite', action='append', default=None,
                        help='Override required JUnit testcase classname; may be passed multiple times')
    args = parser.parse_args()
    try:
        jars, metadata = verify_jars(args.build_dir, args.series)
        required_suites = DEFAULT_REQUIRED_SUITES if args.required_suite is None else args.required_suite
        tests = verify_junit(args.build_dir, args.min_suites, args.min_tests, required_suites)
        checksums = {}
        for jar in jars:
            digest = hashlib.sha256()
            with jar.open('rb') as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b''):
                    digest.update(block)
            checksums[jar.relative_to(args.build_dir).as_posix()] = digest.hexdigest()
        if args.checksum_file:
            args.checksum_file.write_text(''.join(f'{digest}  {path}\n' for path, digest in checksums.items()),
                                          encoding='utf-8')
    except (OSError, ValueError, BadZipFile) as exc:
        print(f'Artifact verification failed: {exc}', file=sys.stderr)
        return 1
    print(json.dumps({'series': args.series, 'mod': metadata, **tests, 'sha256': checksums}, indent=2))
    return 0


if __name__ == '__main__':
    sys.exit(main())
