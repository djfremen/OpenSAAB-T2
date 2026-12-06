import hashlib
import json
from pathlib import Path
import tempfile
import time
import unittest
from unittest.mock import patch
import zipfile

from shell_core import FirmwareStore, EmulatorSession, CORE_SIZES, FRAME_HEADER, validate_frame, digest


class FirmwareTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.size_patch = patch('shell_core.CARD_SIZE', 1024)
        self.size_patch.start()
        self.data = b'A' * 1024
        self.entry = dict(id='english', label='English', language='en', runnable=True,
                          imageSha=hashlib.sha256(self.data).hexdigest(), url='https://example.invalid/image.zip')
        self.archive = self.root / 'image.zip'
        with zipfile.ZipFile(self.archive, 'w') as z:
            z.writestr('firmware.bin', self.data)
        self.entry.update(downloadBytes=self.archive.stat().st_size, zipSha=digest(self.archive))
        self.catalog = self.root / 'catalog.json'
        self.catalog.write_text(json.dumps(dict(schema=1, entries=[self.entry])))
        self.store = FirmwareStore(self.root / 'state', self.catalog)

    def tearDown(self):
        self.size_patch.stop()
        self.temp.cleanup()

    def test_verified_activation_preserves_original(self):
        self.store.accept_archive(self.archive, self.entry)
        self.store.activate(self.entry)
        self.assertEqual(self.store.selected_id, 'english')
        self.assertEqual(self.store.card(self.entry).read_bytes(), self.data)

    def test_bad_archive_and_blocked_image_cannot_change_selection(self):
        self.test_verified_activation_preserves_original()
        self.archive.write_bytes(b'broken')
        with self.assertRaises(ValueError):
            self.store.accept_archive(self.archive, self.entry)
        with self.assertRaises(ValueError):
            self.store.activate(dict(self.entry, runnable=False))
        self.assertEqual(self.store.selected_id, 'english')
        self.assertEqual(self.store.card(self.entry).read_bytes(), self.data)

    def test_cancel_preserves_working_selection(self):
        self.test_verified_activation_preserves_original()
        with self.assertRaises(ValueError):
            self.store.accept_archive(self.archive, self.entry, lambda: True)
        self.assertEqual(self.store.selected_id, 'english')
        self.assertEqual(self.store.card(self.entry).read_bytes(), self.data)

    def test_archive_expansion_and_image_hash_are_checked(self):
        for data in (b'B' * 1024, b'A' * 2048):
            with zipfile.ZipFile(self.archive, 'w') as z:
                z.writestr('../../outside.bin', data)
            e = dict(self.entry, zipSha=digest(self.archive), downloadBytes=self.archive.stat().st_size)
            with self.assertRaises(ValueError):
                self.store.accept_archive(self.archive, e)
            self.assertIsNone(self.store.selected_id)
            self.assertFalse(self.store.card(self.entry).exists())

    def test_import_migrates_without_altering_original(self):
        runtime = self.store.runtime
        runtime.mkdir()
        original = runtime / 'Saab NAO.bin'
        original.write_bytes(self.data)
        self.store.migrate()
        self.assertEqual(self.store.selected_id, 'english')
        self.store.card(self.entry).write_bytes(b'corrupt')
        with self.assertRaises(ValueError):
            self.store.activate(self.entry)
        self.assertEqual(original.read_bytes(), self.data)

    def test_unrecognized_local_image_keeps_truthful_identity(self):
        self.store.runtime.mkdir()
        original = self.store.runtime / 'Saab NAO.bin'
        original.write_bytes(b'Z' * 1024)
        self.store.migrate()
        self.assertEqual(self.store.selected_id, 'imported-local')
        reloaded = FirmwareStore(self.store.state, self.catalog)
        self.assertEqual(reloaded.selected['imageSha'], digest(original))

    def test_invalid_catalog_path_is_rejected(self):
        self.catalog.write_text(json.dumps(dict(schema=1, entries=[dict(self.entry, id='../outside')])))
        with self.assertRaises(ValueError):
            FirmwareStore(self.store.state, self.catalog)

    def test_session_mailbox_and_shutdown_do_not_modify_saved_card(self):
        self.test_verified_activation_preserves_original()
        self.store.runtime.mkdir()
        for name, size in CORE_SIZES.items():
            (self.store.runtime / name).write_bytes(bytes(size))
        binary = self.root / 'engine-fixture'
        binary.write_text('''#!/usr/bin/env python3
import pathlib,sys,time
run=pathlib.Path(sys.argv[sys.argv.index('--output-dir')+1])
mail=run/'interactive-key.txt'
deadline=time.monotonic()+5
while time.monotonic()<deadline:
 if mail.exists():
  value=mail.read_text().strip(); mail.unlink()
  if value=='stop': break
  (run/'observed.txt').write_text(value)
 time.sleep(.01)
''')
        binary.chmod(0o755)
        session = EmulatorSession(binary, self.store)
        try:
            self.assertNotEqual(session.run / 'card.bin', self.store.card(self.entry))
            (session.run / 'card.bin').write_bytes(b'changed session card')
            session.key(16)
            session.pump()
            deadline = time.monotonic() + 3
            while not (session.run / 'observed.txt').exists() and time.monotonic() < deadline:
                time.sleep(.01)
            self.assertEqual((session.run / 'observed.txt').read_text(), 'enter')
        finally:
            session.stop()
        self.assertFalse(session.running)
        self.assertFalse(session.reader.is_alive())
        self.assertEqual(self.store.card(self.entry).read_bytes(), self.data)


class FrameTests(unittest.TestCase):
    def test_only_complete_rgb_frames_are_consumed(self):
        frame = FRAME_HEADER + bytes(320 * 240 * 3)
        self.assertEqual(validate_frame(frame), frame)
        for bad in (frame[:-1], frame + b'X', frame.replace(b'320 240', b'240 320', 1)):
            with self.assertRaises(ValueError):
                validate_frame(bad)


if __name__ == '__main__':
    unittest.main()
