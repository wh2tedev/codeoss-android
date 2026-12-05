#!/usr/bin/env python3
"""Builds the on-device runtime (Node.js, Python, git, ripgrep, ...) from Termux packages.

Termux ships aarch64 builds of these tools for Android (bionic). This script downloads the packages
with their dependencies from the Termux apt repository, unpacks them, follows every symbolic link
(zip files cannot hold them) and writes one zip whose top folder is `usr/`.

The packages are built for the prefix /data/data/com.termux/files/usr. The app does not use that
path: it unpacks the zip to its own folder and starts the programs with LD_LIBRARY_PATH set. That
works for node and python, which locate their files relative to the executable.

usage: fetch-runtime.py <output.zip>
"""
import hashlib
import io
import os
import posixpath
import shutil
import sys
import tarfile
import tempfile
import urllib.request
import zipfile

REPO = 'https://packages.termux.dev/apt/termux-main/'
INDEX = REPO + 'dists/stable/main/binary-aarch64/Packages'
PREFIX = '/data/data/com.termux/files/usr'

ROOTS = ['nodejs', 'python', 'python-pip', 'git', 'ripgrep', 'ca-certificates',
         # A real shell and the usual tools (Android's own sh and toybox are very basic: no colours, poor
         # line editing).
         'bash', 'coreutils', 'grep', 'sed', 'findutils', 'less', 'nano']

# Python libraries with native code. PyPI has no wheels for Android and the device has no compiler, so
# they come prebuilt from Termux. Optional: a name that is not in the repository is skipped with a notice
# instead of failing the build. Each one adds to the size of the APK.
EXTRAS = [
    'python-numpy', 'python-scipy', 'python-pillow', 'python-cryptography', 'python-lxml',
    'python-pandas', 'matplotlib', 'python-yaml', 'python-psutil', 'python-cffi', 'python-orjson',
    'python-bcrypt', 'python-greenlet', 'python-pydantic-core', 'python-sqlalchemy',
]

# Things that make the zip bigger and are of no use on the device.
DROP_DIRS = [
    'include', 'share/man', 'share/doc', 'share/info', 'share/locale', 'share/bash-completion',
    'share/zsh', 'share/fish', 'lib/pkgconfig', 'lib/cmake', 'lib/node_modules/npm/docs',
    'lib/node_modules/npm/man', 'lib/node_modules/corepack', 'var', 'tmp', 'share/gir-1.0',
]
DROP_PYTHON = ['test', 'tests', 'idlelib', 'turtledemo', 'tkinter', 'ensurepip/_bundled-unused']


def fetch(url):
    last = None
    for _ in range(4):
        try:
            with urllib.request.urlopen(url, timeout=120) as r:
                return r.read()
        except Exception as e:  # noqa: BLE001 - retry on any network problem
            last = e
    raise SystemExit('Could not download %s: %s' % (url, last))


def parse_index(text):
    packages = {}
    for stanza in text.split('\n\n'):
        fields = {}
        key = None
        for line in stanza.split('\n'):
            if not line:
                continue
            if line[0] in ' \t' and key:
                fields[key] += '\n' + line.strip()
            elif ':' in line:
                key, value = line.split(':', 1)
                fields[key] = value.strip()
        if 'Package' in fields and 'Filename' in fields:
            packages[fields['Package']] = fields
            for provided in fields.get('Provides', '').split(','):
                name = provided.split('(')[0].strip()
                if name and name not in packages:
                    packages[name] = fields
    return packages


def dependencies(fields):
    names = []
    for part in fields.get('Depends', '').split(','):
        part = part.strip()
        if not part:
            continue
        first = part.split('|')[0]  # take the first alternative
        name = first.split('(')[0].strip()
        if name:
            names.append(name)
    return names


def resolve(packages):
    selected = {}
    queue = list(ROOTS)
    for extra in EXTRAS:
        if extra in packages:
            queue.append(extra)
        else:
            print('  (optional package %s is not in the Termux repository, skipped)' % extra)
    while queue:
        name = queue.pop(0)
        if name not in packages:
            if name in ROOTS:
                raise SystemExit('Package %s is not in the Termux repository' % name)
            print('  (skipping unknown dependency %s)' % name)
            continue
        fields = packages[name]
        real = fields['Package']
        if real in selected:
            continue
        selected[real] = fields
        queue.extend(dependencies(fields))
    return selected


def read_ar(data):
    """Yields (name, bytes) for the members of a .deb (an ar archive)."""
    if data[:8] != b'!<arch>\n':
        raise ValueError('not a .deb file')
    pos = 8
    while pos + 60 <= len(data):
        header = data[pos:pos + 60]
        name = header[:16].decode().strip().rstrip('/')
        size = int(header[48:58].decode().strip())
        pos += 60
        yield name, data[pos:pos + size]
        pos += size + (size % 2)


def unpack_deb(data, staging):
    for name, content in read_ar(data):
        if not name.startswith('data.tar'):
            continue
        with tarfile.open(fileobj=io.BytesIO(content), mode='r:*') as tar:
            for member in tar:
                rel = member.name
                if rel.startswith('./'):
                    rel = rel[2:]
                if not rel.startswith(PREFIX.lstrip('/')):
                    continue
                rel = rel[len(PREFIX.lstrip('/')):].lstrip('/')
                if not rel:
                    continue
                if '..' in rel.split('/'):
                    raise SystemExit('Unsafe path in package: %s' % member.name)
                target = os.path.join(staging, rel)
                if member.isdir():
                    os.makedirs(target, exist_ok=True)
                elif member.issym():
                    os.makedirs(os.path.dirname(target), exist_ok=True)
                    link = member.linkname
                    if link.startswith(PREFIX):
                        link = os.path.relpath(os.path.join(staging, link[len(PREFIX):].lstrip('/')),
                                               os.path.dirname(target))
                    if os.path.lexists(target):
                        os.remove(target)
                    os.symlink(link, target)
                elif member.isfile():
                    os.makedirs(os.path.dirname(target), exist_ok=True)
                    if os.path.lexists(target):
                        os.remove(target)
                    src = tar.extractfile(member)
                    with open(target, 'wb') as out:
                        shutil.copyfileobj(src, out)
                    os.chmod(target, member.mode & 0o777 | 0o600)
                elif member.islnk():
                    # Hard link: copy the file it points to (already unpacked).
                    link = member.linkname
                    if link.startswith('./'):
                        link = link[2:]
                    link = link[len(PREFIX.lstrip('/')):].lstrip('/')
                    os.makedirs(os.path.dirname(target), exist_ok=True)
                    shutil.copyfile(os.path.join(staging, link), target)


def keep_licenses(staging):
    """Copies each package's licence text to share/licenses/<package>/ before share/doc is dropped."""
    doc = os.path.join(staging, 'share', 'doc')
    out = os.path.join(staging, 'share', 'licenses')
    if not os.path.isdir(doc):
        return
    for pkg in sorted(os.listdir(doc)):
        pkg_dir = os.path.join(doc, pkg)
        if not os.path.isdir(pkg_dir):
            continue
        for name in os.listdir(pkg_dir):
            src = os.path.join(pkg_dir, name)
            if name.lower().startswith(('copyright', 'license', 'licence', 'copying', 'notice')) \
                    and os.path.isfile(src):  # isfile follows symbolic links
                os.makedirs(os.path.join(out, pkg), exist_ok=True)
                shutil.copyfile(src, os.path.join(out, pkg, name))


def write_package_list(staging, selected):
    out = os.path.join(staging, 'share', 'licenses')
    os.makedirs(out, exist_ok=True)
    lines = ['Packages in this runtime, from the Termux repository (https://packages.termux.dev).',
             'Build recipes and patches: https://github.com/termux/termux-packages',
             'Licence texts: the folders next to this file, and ../LICENSES.', '']
    for name in sorted(selected):
        fields = selected[name]
        lines.append('%s %s  %s' % (name, fields.get('Version', ''), fields.get('Homepage', '')))
    with open(os.path.join(out, 'PACKAGES.txt'), 'w', encoding='utf-8') as f:
        f.write('\n'.join(lines) + '\n')


def prune(staging):
    keep_licenses(staging)
    for rel in DROP_DIRS:
        shutil.rmtree(os.path.join(staging, rel), ignore_errors=True)
    lib = os.path.join(staging, 'lib')
    for entry in os.listdir(lib) if os.path.isdir(lib) else []:
        if entry.startswith('python3'):
            for rel in DROP_PYTHON:
                shutil.rmtree(os.path.join(lib, entry, rel), ignore_errors=True)
    for root, dirs, files in os.walk(staging):
        for d in list(dirs):
            if d == '__pycache__':
                shutil.rmtree(os.path.join(root, d), ignore_errors=True)
                dirs.remove(d)
        for f in files:
            if f.endswith(('.a', '.la', '.pyc')):
                path = os.path.join(root, f)
                if os.path.lexists(path):
                    os.remove(path)


DEDUP_MIN = 16 * 1024  # smaller files are not worth a link
LINKS_FILE = 'usr/.codeoss-links'


def file_digest(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def write_zip(staging, output):
    """Zips the staging folder. Termux packages hold many identical files (every git command is a copy of
    the git binary, libicudata exists under three names, ...) and the zip has no links, so each copy would be
    stored in full. Identical files are stored once and listed in usr/.codeoss-links as "link<TAB>target";
    the app turns them back into symbolic links when it unpacks the runtime."""
    count = 0
    seen = {}  # content hash -> archive name of the copy that was stored
    links = []
    with zipfile.ZipFile(output, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for root, dirs, files in os.walk(staging, followlinks=True):
            dirs.sort()
            for f in sorted(files):
                path = os.path.join(root, f)
                if not os.path.exists(path):  # dangling link
                    continue
                arc = posixpath.join('usr', os.path.relpath(path, staging).replace(os.sep, '/'))
                count += 1
                if os.path.getsize(path) >= DEDUP_MIN:
                    digest = file_digest(path)
                    if digest in seen:
                        links.append('%s\t%s' % (arc, seen[digest]))
                        continue
                    seen[digest] = arc
                z.write(path, arc)
        z.writestr(LINKS_FILE, '\n'.join(links) + '\n')
    print('%d files, %d of them stored as links to an identical file' % (count, len(links)))
    return count


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    output = os.path.abspath(sys.argv[1])
    print('Reading the package index ...')
    packages = parse_index(fetch(INDEX).decode('utf-8', 'replace'))
    selected = resolve(packages)
    print('Packages (%d): %s' % (len(selected), ', '.join(sorted(selected))))

    work = tempfile.mkdtemp(prefix='termux-runtime-')
    try:
        staging = os.path.join(work, 'usr')
        os.makedirs(staging)
        for name in sorted(selected):
            fields = selected[name]
            url = REPO + fields['Filename'].lstrip('./')
            print('  %s %s' % (name, fields.get('Version', '')))
            unpack_deb(fetch(url), staging)
        prune(staging)
        write_package_list(staging, selected)

        for required in ('bin/node', 'bin/python3', 'bin/rg', 'bin/bash'):
            if not os.path.exists(os.path.join(staging, required)):
                raise SystemExit('The runtime has no %s' % required)

        os.makedirs(os.path.dirname(output), exist_ok=True)
        count = write_zip(staging, output)
        print('Wrote %s: %d files, %.1f MiB' % (output, count, os.path.getsize(output) / 1048576))
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == '__main__':
    main()
