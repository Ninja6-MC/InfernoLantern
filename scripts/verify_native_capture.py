#!/usr/bin/env python3
"""Fingerprint a frozen Linux Paper capture without opening SQLite or running Paper."""

from contextlib import contextmanager
import hashlib
import os
import re
import stat
import sys


RUNTIME = b'plugins/InfernoLantern/native-runtime'
DATABASE = RUNTIME + b'/lanterns.db'
OVERWORLD = b'world/dimensions/minecraft/overworld/'
PLAYER = rb'world/players/data/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.dat'
REGION = rb'/r\.-?[0-9]+\.-?[0-9]+\.mca'
SIDECARS = {DATABASE + suffix for suffix in (b'-wal', b'-shm', b'-journal')}
MAX_ENTRIES = 100_000
MAX_BYTES = 256 * 1024**3
MAX_DEPTH = 64
MAX_PATH = 4096
CHUNK = 1024**2


@contextmanager
def directory(path, parent=None):
    # O_NOFOLLOW applies only to the last component of each open.
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    fd = os.open(b'/' if path.startswith(b'/') else b'.', flags, dir_fd=parent)
    try:
        for component in path.split(b'/'):
            if component and component != b'.':
                child = os.open(component, flags, dir_fd=fd)
                os.close(fd)
                fd = child
        yield fd
    finally:
        os.close(fd)


def identity(info):
    return (info.st_dev, info.st_ino, info.st_mode, info.st_nlink,
            info.st_size, info.st_mtime_ns, info.st_ctime_ns)


def hash_file(parent, name, info):
    fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent)
    try:
        if identity(os.fstat(fd)) != identity(info):
            raise ValueError
        digest = hashlib.sha256()
        remaining = info.st_size
        while remaining:
            block = os.read(fd, min(CHUNK, remaining))
            if not block:
                raise ValueError
            digest.update(block)
            remaining -= len(block)
        if os.read(fd, 1) or identity(os.fstat(fd)) != identity(info):
            raise ValueError
        return digest.digest()
    finally:
        os.close(fd)


def scan(root, hashes=None):
    entries = {}
    total = 0

    def record(path, info):
        if (len(entries) >= MAX_ENTRIES or len(path) > MAX_PATH
                or path.count(b'/') >= MAX_DEPTH or path in entries):
            raise ValueError
        entries[path] = identity(info)

    def visit(fd, path, info):
        nonlocal total
        record(path, info)
        if identity(os.fstat(fd)) != entries[path]:
            raise ValueError
        with os.scandir(fd) as children:
            for child in children:
                name = os.fsencode(child.name)
                relative = path + b'/' + name
                node = os.stat(name, dir_fd=fd, follow_symlinks=False)
                if stat.S_ISDIR(node.st_mode) and relative not in SIDECARS:
                    with directory(name, fd) as subdir:
                        visit(subdir, relative, node)
                elif stat.S_ISREG(node.st_mode) and node.st_nlink == 1:
                    total += node.st_size
                    if total > MAX_BYTES:
                        raise ValueError
                    record(relative, node)
                    if hashes is not None:
                        hashes[relative] = hash_file(fd, name, node)
                else:
                    raise ValueError
        if identity(os.fstat(fd)) != entries[path]:
            raise ValueError

    with directory(os.fsencode(root)) as base:
        for tree in (b'world', RUNTIME):
            with directory(tree, base) as fd:
                visit(fd, tree, os.fstat(fd))
    return entries


def fingerprint(root):
    hashes = {}
    entries = scan(root, hashes)
    if entries != scan(root):
        raise ValueError
    nonempty = {path for path in hashes if entries[path][4]}
    required = {DATABASE, DATABASE + b'.owner', b'world/level.dat'}
    patterns = (PLAYER, OVERWORLD + b'region' + REGION, OVERWORLD + b'entities' + REGION)
    if not required <= nonempty or any(
            not any(re.fullmatch(pattern, path) for path in nonempty) for pattern in patterns):
        raise ValueError
    digest = hashlib.sha256(b'InfernoLantern/native-capture/v1\0')
    for path in sorted(hashes):
        digest.update(len(path).to_bytes(4, 'big'))
        digest.update(path)
        digest.update(hashes[path])
    return digest.hexdigest(), bool(hashes.keys() & SIDECARS)


def main(args):
    if len(args) == 2 and args[0] == 'fingerprint':
        expected = None
    elif (len(args) == 4 and args[0] == 'verify' and args[2] == '--expected-sha256'
          and re.fullmatch('[0-9a-f]{64}', args[3])):
        expected = args[3]
    else:
        print('Usage: fingerprint ROOT | verify ROOT --expected-sha256 LOWERCASE_HEX', file=sys.stderr)
        return 2
    if not sys.platform.startswith('linux') or not args[1]:
        print('A Linux capture directory is required.', file=sys.stderr)
        return 2
    try:
        actual, sidecars = fingerprint(args[1])
    except (OSError, ValueError, OverflowError):
        print('HOLD: capture incomplete, unsafe, unreadable, over limits or changing.', file=sys.stderr)
        return 2
    if expected is None:
        print(actual)
        return 0
    if sidecars:
        print('HOLD: SQLite sidecars present. Preserve the entire set.', file=sys.stderr)
    if actual != expected:
        print('HOLD: capture digest mismatch.', file=sys.stderr)
        return 1
    print('Capture bytes match. Startup is not authorized by this check.')
    return 3 if sidecars else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
