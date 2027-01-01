import pathlib
import tarfile
import tempfile
import unittest

import package_release as release


class PackageReleaseTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = pathlib.Path(folder.name)

    def test_the_version_is_the_one_of_the_project(self):
        pom = (release.ROOT / 'pom.xml').read_text()
        self.assertRegex(release.version_of(pom), r'^\d+\.\d+\.\d+(-SNAPSHOT)?$')

    def test_it_says_everything_that_prevents_a_release(self):
        self.assertEqual(4, len(list(release.problems(self.root, '1.0.0-SNAPSHOT', [' M pom.xml']))))

    def test_nothing_prevents_a_complete_release(self):
        (self.root / 'LICENSE').write_text('a licence')
        (self.root / 'docs/releases').mkdir(parents=True)
        (self.root / 'docs/releases/1.0.0.md').write_text('notes')
        self.assertEqual([], list(release.problems(self.root, '1.0.0', [])))

    def test_the_same_files_give_the_same_archive(self):
        (self.root / 'app').mkdir()
        (self.root / 'app/b.jar').write_bytes(b'b')
        (self.root / 'app/a.jar').write_bytes(b'a')
        archives = []
        for name in ('one', 'two'):
            (self.root / 'app/a.jar').touch()
            entries = [*release.files(self.root / 'app', 'app'), (b'1.0.0\n', 'VERSION')]
            release.pack(self.root / name, 'product-1.0.0', entries, 1000)
            archives.append((self.root / name).read_bytes())
        self.assertEqual(*archives)
        with tarfile.open(self.root / 'one') as archive:
            self.assertEqual(['product-1.0.0/VERSION', 'product-1.0.0/app', 'product-1.0.0/app/a.jar', 'product-1.0.0/app/b.jar'],
                             archive.getnames())


if __name__ == '__main__':
    unittest.main()
