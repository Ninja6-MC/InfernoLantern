from contextlib import redirect_stderr, redirect_stdout
import hashlib
from io import StringIO
import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

from scripts import verify_native_capture as verifier


RUNTIME = 'plugins/InfernoLantern/native-runtime/'
DATABASE = RUNTIME + 'lanterns.db'
PLAYER = 'world/players/data/92d74dda-76fe-332c-b669-d0daddfb7952.dat'
OVERWORLD = 'world/dimensions/minecraft/overworld/'
FILES = {
    DATABASE: b'opaque database',
    DATABASE + '.owner': b'owner',
    'world/level.dat': b'level',
    PLAYER: b'player',
    OVERWORLD + 'region/r.0.-2.mca': b'region',
    OVERWORLD + 'entities/r.0.-2.mca': b'entities',
}


@unittest.skipUnless(sys.platform.startswith('linux'), 'Linux capture layout')
class NativeCaptureTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name) / 'private-locator'
        for name, payload in FILES.items():
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(payload)

    def cli(self, *args, status=0):
        out, err = StringIO(), StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = verifier.main(list(args))
        self.assertEqual(status, code, err.getvalue())
        for sensitive in (str(self.root), 'private-locator', PLAYER, DATABASE):
            self.assertNotIn(sensitive, out.getvalue() + err.getvalue())
        return out.getvalue(), err.getvalue()

    def pin(self):
        out, err = self.cli('fingerprint', str(self.root))
        self.assertRegex(out, r'^[a-f0-9]{64}\n\Z')
        self.assertEqual('', err)
        return out.strip()

    def verify(self, pin, status=0):
        return self.cli('verify', str(self.root), '--expected-sha256', pin, status=status)

    def test_canonical_copy_and_no_capture_writes(self):
        def snapshot():
            return {p: (p.stat().st_ctime_ns, p.read_bytes() if p.is_file() else None)
                    for p in self.root.rglob('*')}

        before = snapshot()
        records = b''.join(len(name).to_bytes(4, 'big') + name.encode()
                           + hashlib.sha256(data).digest() for name, data in sorted(FILES.items()))
        pin = hashlib.sha256(b'InfernoLantern/native-capture/v1\0' + records).hexdigest()
        self.assertEqual(pin, self.pin())
        self.assertIn('Startup is not authorized', self.verify(pin)[0])
        self.assertEqual(before, snapshot())
        copy = shutil.copytree(self.root, self.root.parent / 'copy')
        (copy / 'server.properties').write_text('outside scope')
        self.cli('verify', str(copy), '--expected-sha256', pin)

    def test_all_required_parts_nonempty_and_present(self):
        for name, data in FILES.items():
            with self.subTest(name=name):
                path = self.root / name
                path.unlink()
                self.cli('fingerprint', str(self.root), status=2)
                path.touch()
                self.cli('fingerprint', str(self.root), status=2)
                path.write_bytes(data)

    def test_same_size_substitution_in_each_required_part(self):
        pin = self.pin()
        for name, data in FILES.items():
            with self.subTest(name=name):
                path = self.root / name
                path.write_bytes(b'x' * len(data))
                self.verify(pin, 1)
                path.write_bytes(data)

    def test_path_and_membership_include_optional_files_in_both_trees(self):
        initial = self.pin()
        for tree in ('world', RUNTIME):
            path = self.root / tree / 'extra'
            path.touch()
            self.verify(initial, 1)
            pin = self.pin()
            moved = path.rename(path.with_name('renamed'))
            self.verify(pin, 1)
            moved.unlink()
            self.verify(pin, 1)

    def test_noncanonical_player_and_region_names_do_not_count(self):
        for name, replacement in ((PLAYER, 'player.dat'), (PLAYER, Path(PLAYER).name + '_old'),
                                  (OVERWORLD + 'region/r.0.-2.mca', 'other.mca')):
            path = self.root / name
            moved = path.rename(path.with_name(replacement))
            self.cli('fingerprint', str(self.root), status=2)
            moved.rename(path)

    def test_sidecars_included_and_always_hold(self):
        initial = self.pin()
        for suffix in ('-wal', '-shm', '-journal'):
            sidecar = self.root / (DATABASE + suffix)
            sidecar.touch()
            self.assertIn('sidecars', self.verify(initial, 1)[1])
            pin = self.pin()
            self.assertIn('HOLD', self.verify(pin, 3)[1])
            sidecar.write_bytes(b'changed')
            self.verify(pin, 1)
            sidecar.unlink()
            self.verify(pin, 1)

    def test_invalid_expected_digest_and_missing_argument(self):
        for pin in ('', 'A' * 64, '0' * 63, 'a' * 65, 'z' * 64, 'a' * 64 + '\n'):
            self.verify(pin, 2)
        self.cli('verify', str(self.root), status=2)
        self.cli('fingerprint', '', status=2)

    def test_rejects_links_including_ancestors_and_fifo(self):
        link = self.root.parent / 'alias'
        link.symlink_to(self.root.parent)
        self.cli('fingerprint', str(link / self.root.name), status=2)
        extra = self.root / 'world/extra'
        for target in (self.root / PLAYER, self.root / RUNTIME):
            extra.symlink_to(target)
            self.cli('fingerprint', str(self.root), status=2)
            extra.unlink()
        os.link(self.root / PLAYER, extra)
        self.cli('fingerprint', str(self.root), status=2)
        extra.unlink()
        os.mkfifo(extra)
        self.cli('fingerprint', str(self.root), status=2)

    def test_mutation_while_streaming(self):
        read = os.read

        def mutate(fd, count):
            data = read(fd, count)
            if data == FILES[PLAYER]:
                (self.root / PLAYER).write_bytes(b'longer player')
            return data

        with patch.object(os, 'read', mutate):
            self.cli('fingerprint', str(self.root), status=2)

    def test_tree_change_after_first_pass(self):
        scan = verifier.scan

        def mutate(root, hashes=None):
            result = scan(root, hashes)
            if hashes is not None:
                (self.root / 'world/added').touch()
            return result

        with patch.object(verifier, 'scan', mutate):
            self.cli('fingerprint', str(self.root), status=2)

    def test_limits_and_small_reads(self):
        for limit in ('MAX_BYTES', 'MAX_ENTRIES', 'MAX_PATH', 'MAX_DEPTH'):
            with self.subTest(limit=limit), patch.object(verifier, limit, 1):
                self.cli('fingerprint', str(self.root), status=2)
        pin = self.pin()
        with patch.object(verifier, 'CHUNK', 2):
            self.verify(pin)
