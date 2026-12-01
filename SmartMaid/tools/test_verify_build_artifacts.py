"""Synthetic CLI tests; never use the project's build directory."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile


class VerifyBuildArtifactsTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.libs = self.root / 'libs'
        self.libs.mkdir()
        self.reports = self.root / 'test-results' / 'test'
        self.reports.mkdir(parents=True)
        self.xml = self.reports / 'TEST-ExampleTest.xml'
        self.binary = self.libs / 'smartmaid-0.1.3.jar'
        self.checksums = self.root / 'SHA256SUMS'
        with ZipFile(self.libs / 'smartmaid-0.1.3-sources.jar', 'w') as jar:
            jar.writestr('Example.kt', 'class Example')
        self.make_binary()
        self.make_xml()

    def make_binary(self, minecraft='~26.2', *, fabric_api='>=0.161.0+26.2', pal='>=1.2.6', description='A test mod'):
        metadata = {
            'id': 'smartmaid', 'version': '0.1.3', 'description': description, 'depends': {
                    'minecraft': minecraft, 'fabricloader': '>=0.19.5', 'java': '>=25',
                    'fabric-api': fabric_api, 'player_animation_library': pal,
                    'fabric-language-kotlin': '>=1.14.2+kotlin.2.4.21',
                },
        }
        with ZipFile(self.binary, 'w') as jar:
            jar.writestr('fabric.mod.json', json.dumps(metadata))

    def make_xml(self, status='', *, tests=1, case=True):
        counters = {item: int(status == node) for item, node in (
            ('failures', 'failure'), ('errors', 'error'), ('skipped', 'skipped'))}
        attributes = ' '.join(f'{key}="{value}"' for key, value in counters.items())
        outcome = f'<{status}/>' if status else ''
        testcase = f'<testcase classname="ExampleTest" name="runs">{outcome}</testcase>' if case else ''
        self.xml.write_text(f'<testsuite tests="{tests}" {attributes}>{testcase}</testsuite>', encoding='utf-8')

    def run_verifier(self, series='26.2'):
        return subprocess.run([
            sys.executable, str(Path(__file__).with_name('verify_build_artifacts.py')),
            series, '--build-dir', str(self.root), '--checksum-file', str(self.checksums),
            '--min-suites', '1', '--min-tests', '1', '--required-suite', 'ExampleTest',
        ], check=False, capture_output=True, text=True)

    def run_verifier_without_suite_override(self):
        return subprocess.run([
            sys.executable, str(Path(__file__).with_name('verify_build_artifacts.py')),
            '26.2', '--build-dir', str(self.root), '--min-suites', '1', '--min-tests', '1',
        ], check=False, capture_output=True, text=True)

    def run_default_verifier(self):
        return subprocess.run([
            sys.executable, str(Path(__file__).with_name('verify_build_artifacts.py')),
            '26.2', '--build-dir', str(self.root), '--required-suite', 'ExampleTest',
        ], check=False, capture_output=True, text=True)

    def test_accepts_build_and_records_counts_cases_and_checksums(self):
        result = self.run_verifier()
        self.assertEqual(result.returncode, 0, result.stderr)
        summary = json.loads(result.stdout)
        self.assertEqual(summary['suites'], 1)
        self.assertEqual(summary['tests'], 1)
        self.assertEqual(summary['cases'], ['ExampleTest#runs'])
        expected = hashlib.sha256(self.binary.read_bytes()).hexdigest()
        self.assertIn(f'{expected}  libs/{self.binary.name}', self.checksums.read_text())
        self.assertEqual(len(self.checksums.read_text().splitlines()), 2)

    def test_accepts_26_3_only_with_its_own_dependency_floors(self):
        self.make_binary(minecraft='~26.3', fabric_api='>=0.161.0+26.3')
        result = self.run_verifier('26.3')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('player_animation_library', result.stderr)
        self.make_binary(minecraft='~26.3', fabric_api='>=0.161.0+26.3', pal='>=1.2.7')
        result = self.run_verifier('26.3')
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_rejects_wrong_matrix_metadata(self):
        self.make_binary(minecraft='~26.3')
        result = self.run_verifier()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('minecraft', result.stderr)

    def test_rejects_a_single_report_without_the_normal_suite_floor(self):
        result = self.run_default_verifier()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('coverage too small', result.stderr)

    def test_rejects_when_any_required_regression_suite_is_missing(self):
        result = self.run_verifier_without_suite_override()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('required junit suites missing', result.stderr.lower())

    def test_rejects_unresolved_placeholder_anywhere_in_metadata(self):
        self.make_binary(description='${unexpanded_description}')
        result = self.run_verifier()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('unresolved placeholder', result.stderr.lower())

    def test_rejects_missing_empty_inconsistent_or_nonpassing_xml(self):
        self.xml.unlink()
        for status in ('missing', 'empty', 'inconsistent', 'failure', 'error', 'skipped'):
            with self.subTest(status=status):
                if status != 'missing':
                    self.make_xml(status if status in ('failure', 'error', 'skipped') else '',
                                  tests=0 if status == 'empty' else 1,
                                  case=status not in ('empty', 'inconsistent'))
                result = self.run_verifier()
                self.assertNotEqual(result.returncode, 0)
                self.assertIn('JUnit', result.stderr)


if __name__ == '__main__':
    unittest.main()
