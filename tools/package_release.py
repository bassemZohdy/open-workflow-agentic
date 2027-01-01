#!/usr/bin/env python3
"""Builds the files of a release into target/release: the application, its list of components (SBOM) and the checksums.

    python3 tools/package_release.py [--trial]

The version comes from pom.xml. A release needs a version without -SNAPSHOT, a LICENSE file, the notes docs/releases/<version>.md
and a git tree without changes. --trial leaves out these checks, to try the packaging. It runs no tests: the CI has done that for the
commit. It publishes nothing. See docs/releases/README.md.
"""
import argparse, gzip, hashlib, io, json, pathlib, re, subprocess, sys, tarfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
NAME = 'open-workflow-agentic'
APP = 'apps/app-runtime'
CYCLONEDX = 'org.cyclonedx:cyclonedx-maven-plugin:2.9.3:makeBom'
# What an operator needs next to the application.
BESIDE = ['CHANGELOG.md', 'deploy']


def version_of(pom):
    """The version of the project itself: the first one after its own artifactId."""
    return re.search(r'<artifactId>[^<]+</artifactId>\s*<version>([^<]+)</version>', pom).group(1)


def problems(root, version, changes):
    """Why this cannot be a release."""
    if version.endswith('-SNAPSHOT'):
        yield f'{version} is not the version of a release'
    if not (root / 'LICENSE').is_file():
        yield 'there is no LICENSE file, so nobody would be allowed to use the release'
    if not (root / f'docs/releases/{version}.md').is_file():
        yield f'docs/releases/{version}.md is missing'
    if changes:
        yield 'the git tree has changes: ' + ', '.join(changes)


def pack(target, folder, entries, when):
    """The same input gives the same archive: sorted, without an owner, and with the time of the commit."""
    def plain(info):
        info.uid = info.gid = 0
        info.uname = info.gname = ''
        info.mtime = when
        info.mode = 0o755 if info.isdir() else 0o644
        return info

    with open(target, 'wb') as file, gzip.GzipFile(filename='', fileobj=file, mode='wb', mtime=when) as zipped, \
            tarfile.open(fileobj=zipped, mode='w') as archive:
        for source, name in sorted(entries, key=lambda entry: entry[1]):
            if isinstance(source, bytes):
                info = plain(tarfile.TarInfo(f'{folder}/{name}'))
                info.size = len(source)
                archive.addfile(info, io.BytesIO(source))
            else:
                archive.add(source, f'{folder}/{name}', recursive=False, filter=plain)


def files(source, name):
    yield source, name
    if source.is_dir():
        for path in source.rglob('*'):
            yield path, f'{name}/{path.relative_to(source).as_posix()}'


def git(*arguments):
    return subprocess.run(['git', '-C', str(ROOT), *arguments], check=True, capture_output=True, text=True).stdout


def main():
    options = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    options.add_argument('--trial', action='store_true', help='leave out the checks of a release')
    options = options.parse_args()
    version = version_of((ROOT / 'pom.xml').read_text())
    found = list(problems(ROOT, version, git('status', '--porcelain').splitlines()))
    if found:
        print('\n'.join(('' if not options.trial else 'trial: ') + problem for problem in found), file=sys.stderr)
        if not options.trial:
            return 1
    subprocess.run(['mvn', '-B', '-q', '-pl', APP, '-am', '-DskipTests', '-DskipITs', 'clean', 'package', CYCLONEDX,
                    '-DoutputFormat=json', '-DincludeTestScope=false'], cwd=ROOT, check=True)
    commit, when = git('log', '-1', '--format=%H %ct').split()
    folder, out = f'{NAME}-{version}', ROOT / 'target/release'
    out.mkdir(parents=True, exist_ok=True)
    for old in out.iterdir():
        old.unlink()
    entries = [*files(ROOT / APP / 'target/quarkus-app', 'app'), (f'{version}\n{commit}\n'.encode(), 'VERSION')]
    for name in [*BESIDE, *(each for each in ('LICENSE',) if (ROOT / each).is_file())]:
        entries += files(ROOT / name, name)
    pack(out / f'{folder}.tar.gz', folder, entries, int(when))
    sbom = json.loads((ROOT / APP / 'target/bom.json').read_text())
    (out / f'{folder}-sbom.cdx.json').write_text(json.dumps(sbom, indent=2) + '\n')
    sums = [f'{hashlib.sha256(path.read_bytes()).hexdigest()}  {path.name}\n' for path in sorted(out.iterdir())]
    (out / 'SHA256SUMS').write_text(''.join(sums))
    print(''.join(sums) + f'{len(sbom["components"])} components')
    return 0


if __name__ == '__main__':
    sys.exit(main())
