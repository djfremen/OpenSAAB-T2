# SPDX-License-Identifier: MPL-2.0
"""Linux shell services. No GUI calls or diagnostic adapter commands."""
from collections import deque
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import threading
import time
import urllib.request
import uuid
import zipfile

CORE_SIZES = {'eprom.bin': 262144, 'opsys.dwn': 229352, 'candi.bin': 65544}
CARD_SIZE = 32 * 1024 * 1024
FRAME_HEADER = b'P6\n320 240\n255\n'


def digest(path):
    h = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()


def atomic(path, data):
    path = Path(path)
    temp = path.with_name('.' + path.name + '-' + uuid.uuid4().hex)
    try:
        temp.write_bytes(data)
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def validate_frame(data):
    if not data.startswith(FRAME_HEADER) or len(data) != len(FRAME_HEADER) + 320 * 240 * 3:
        raise ValueError('Incomplete firmware frame')
    return data


class FirmwareStore:
    def __init__(self, state, catalog):
        self.state = Path(state)
        self.runtime = self.state / 'runtime'
        self.directory = self.state / 'firmware'
        self.directory.mkdir(parents=True, exist_ok=True)
        catalog = json.loads(Path(catalog).read_text())
        self.entries = catalog['entries']
        if catalog['schema'] != 1 or not self.entries:
            raise ValueError('Invalid firmware catalog')
        ids = set()
        for entry in self.entries:
            if (not re.fullmatch(r'[A-Za-z0-9_.-]+', entry['id']) or entry['id'] in ids
                    or not re.fullmatch(r'[a-f0-9]{64}', entry['imageSha'])):
                raise ValueError('Invalid firmware catalog entry')
            ids.add(entry['id'])
        local = self.directory / 'imported-local.json'
        if local.exists():
            entry = json.loads(local.read_text())
            if entry['id'] != 'imported-local' or not re.fullmatch(r'[a-f0-9]{64}', entry['imageSha']):
                raise ValueError('Invalid local firmware record')
            self.entries.append(entry)
        self.migrate()

    def migrate(self):
        previous = self.runtime / 'Saab NAO.bin'
        if self.selected_id or not previous.is_file() or previous.stat().st_size != CARD_SIZE:
            return
        checksum = digest(previous)
        entry = next((e for e in self.entries if e['runnable'] and e['imageSha'] == checksum), None)
        if entry is None:
            entry = dict(id='imported-local', label='Imported local firmware', language='local',
                         runnable=True, imageSha=checksum, url='', downloadBytes=0, zipSha='')
            atomic(self.directory / 'imported-local.json', json.dumps(entry).encode())
            self.entries = [e for e in self.entries if e['id'] != entry['id']] + [entry]
        if not self.card(entry).exists():
            shutil.copy2(previous, self.card(entry))
        self.activate(entry)

    @property
    def selected_id(self):
        try:
            return (self.directory / 'active.txt').read_text().strip()
        except FileNotFoundError:
            return None

    @property
    def selected(self):
        return next((e for e in self.entries if e['id'] == self.selected_id and e['runnable']), None)

    def card(self, entry):
        return self.directory / (entry['id'] + '.bin')

    def validate_core(self):
        for name, size in CORE_SIZES.items():
            p = self.runtime / name
            if not p.is_file() or p.stat().st_size != size:
                raise ValueError('Import your runtime folder first: missing or invalid ' + name)

    def validate_card(self, entry):
        p = self.card(entry)
        if not entry['runnable']:
            raise ValueError('This firmware is download-only. Choose a runnable image.')
        if not p.is_file() or p.stat().st_size != CARD_SIZE or digest(p) != entry['imageSha']:
            raise ValueError('Firmware is missing or its checksum failed; download a verified copy.')

    def activate(self, entry):
        self.validate_card(entry)
        atomic(self.directory / 'active.txt', entry['id'].encode())

    def import_runtime(self, source):
        source = Path(source)
        for name, size in CORE_SIZES.items():
            p = source / name
            if not p.is_file() or p.stat().st_size != size:
                raise ValueError('Invalid runtime file: ' + name)
        if self.runtime.exists():
            raise ValueError('Existing runtime was preserved. Change languages through Firmware selection.')
        with tempfile.TemporaryDirectory(prefix='import-', dir=self.state) as tmp:
            stage = Path(tmp) / 'runtime'
            stage.mkdir()
            for name in CORE_SIZES:
                shutil.copy2(source / name, stage / name)
            legacy = source / 'Saab NAO.bin'
            if legacy.is_file() and legacy.stat().st_size == CARD_SIZE:
                shutil.copy2(legacy, stage / legacy.name)
            stage.rename(self.runtime)
        self.migrate()

    def accept_archive(self, archive, entry, cancelled=lambda: False):
        if cancelled():
            raise ValueError('Cancelled; previous selection preserved.')
        if (not entry['runnable'] or Path(archive).stat().st_size != entry['downloadBytes']
                or digest(archive) != entry['zipSha']):
            raise ValueError('Archive checksum or size failed; previous selection preserved.')
        with zipfile.ZipFile(archive) as z, tempfile.TemporaryDirectory(dir=self.directory) as tmp:
            members = [i for i in z.infolist() if not i.is_dir()]
            if len(members) != 1 or not members[0].filename.lower().endswith('.bin') or members[0].file_size != CARD_SIZE:
                raise ValueError('Unexpected firmware archive contents')
            image = Path(tmp) / 'card.bin'
            with z.open(members[0]) as src, image.open('wb') as out:
                remaining = CARD_SIZE
                while remaining:
                    if cancelled():
                        raise ValueError('Cancelled; previous selection preserved.')
                    chunk = src.read(min(1024 * 1024, remaining))
                    if not chunk:
                        raise ValueError('Truncated firmware image')
                    out.write(chunk)
                    remaining -= len(chunk)
                if src.read(1):
                    raise ValueError('Oversized firmware image')
            if digest(image) != entry['imageSha']:
                raise ValueError('Image checksum failed; previous selection preserved.')
            if cancelled():
                raise ValueError('Cancelled; previous selection preserved.')
            os.replace(image, self.card(entry))

    def download(self, entry, cancel, progress):
        if not entry['runnable'] or not entry['url'].startswith('https://'):
            raise ValueError('This image cannot be downloaded for use.')
        with tempfile.TemporaryDirectory(dir=self.directory) as tmp:
            archive = Path(tmp) / 'download.zip'
            deadline = time.monotonic() + 60
            request = urllib.request.Request(entry['url'], headers={'User-Agent': 'OpenSAAB'})
            with urllib.request.urlopen(request, timeout=10) as response, archive.open('wb') as out:
                total = 0
                while True:
                    if cancel.is_set() or time.monotonic() > deadline:
                        raise ValueError('Cancelled or timed out; previous selection preserved.')
                    chunk = response.read(65536)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > entry['downloadBytes']:
                        raise ValueError('Download exceeds expected size')
                    out.write(chunk)
                    progress(total, entry['downloadBytes'])
            self.accept_archive(archive, entry, cancel.is_set)
            if cancel.is_set():
                raise ValueError('Cancelled; previous selection preserved.')
            self.activate(entry)


class EmulatorSession:
    def __init__(self, binary, store):
        store.validate_core()
        selected = store.selected
        if selected is None:
            raise ValueError('Choose a firmware language first.')
        store.validate_card(selected)
        self.run = store.state / 'runs' / (time.strftime('%Y%m%d-%H%M%S-') + uuid.uuid4().hex[:8])
        self.run.mkdir(parents=True)
        card = self.run / 'card.bin'
        shutil.copy2(store.card(selected), card)
        self.keys = deque(maxlen=16)
        self.console = bytearray()
        self.lock = threading.Lock()
        self.frame_stamp = None
        self.log = (self.run / 'console.log').open('wb')
        args = [str(binary), '--interactive-headless', '--research-harness', '--candi-native-link',
                '--candi-on-demand', '--max-insns', '50000000000', '--output-dir', str(self.run),
                '--boot', str(store.runtime / 'eprom.bin'), '--opsys', str(store.runtime / 'opsys.dwn'),
                '--candi-firmware', str(store.runtime / 'candi.bin'), str(card)]
        try:
            self.process = subprocess.Popen(args, cwd=self.run, stdout=subprocess.PIPE,
                                            stderr=subprocess.STDOUT, env=dict(os.environ, LOAD_TEST_ACCELERATE='1'))
        except Exception:
            self.log.close()
            raise
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()
        try:
            atomic(store.state / 'latest-session.json', json.dumps(dict(pid=self.process.pid,
                   mode='offline', architecture='x86_64', run=str(self.run), firmware=selected['id'])).encode())
        except OSError:
            pass  # Convenience metadata must not orphan a running child.

    def _read(self):
        size = 0
        try:
            while True:
                chunk = self.process.stdout.read1(4096)
                if not chunk:
                    break
                if size < 16 * 1024 * 1024:
                    part = chunk[:16 * 1024 * 1024 - size]
                    self.log.write(part)
                    self.log.flush()
                    size += len(part)
                with self.lock:
                    self.console.extend(chunk)
                    del self.console[:-24000]
        finally:
            self.process.stdout.close()
            self.log.close()

    @property
    def running(self):
        return self.process.poll() is None

    def text(self):
        with self.lock:
            return self.console.decode(errors='replace')

    def key(self, code):
        if self.running and len(self.keys) < self.keys.maxlen:
            self.keys.append('enter' if code == 16 else f'0x{code:02x}')

    def pump(self):
        mailbox = self.run / 'interactive-key.txt'
        if self.running and self.keys and not mailbox.exists():
            atomic(mailbox, (self.keys.popleft() + '\n').encode())

    def frame(self):
        file = self.run / 'live.ppm'
        stamp = file.stat().st_mtime_ns
        if stamp == self.frame_stamp:
            return None
        data = validate_frame(file.read_bytes())
        self.frame_stamp = stamp
        return data

    def stop(self):
        self.keys.clear()
        if self.running:
            try:
                atomic(self.run / 'interactive-key.txt', b'stop\n')
            except OSError:
                self.process.terminate()
            try:
                self.process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                self.process.terminate()
                try:
                    self.process.wait(timeout=1)
                except subprocess.TimeoutExpired:
                    self.process.kill()
                    self.process.wait()
        self.reader.join(timeout=1)
