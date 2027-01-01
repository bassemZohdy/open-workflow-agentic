"""Own a Linux preview process family, including plugin grandchildren. Not an untrusted-process sandbox.

Each component runs in a session of its own, which its descendants inherit. Closing the job kills every process of that
session. Unlike the Windows job, the kernel does not do this if the controller itself is killed.
"""
import os
import signal
import subprocess
import sys
import time
from pathlib import Path


class OwnedProcess(subprocess.Popen):
    def close(self):
        for stream in (self.stdout, self.stderr):
            if stream:
                stream.close()


class OwnedJob:
    def __init__(self):
        if not sys.platform.startswith('linux'):
            raise RuntimeError('This preview process family requires Linux')
        self.handle = None  # The session, which has the id of its first process.
        self.summary = None

    def start(self, arguments, **options):
        if self.handle or self.summary:
            raise RuntimeError('A preview job starts one process')
        process = OwnedProcess(arguments, stdin=subprocess.DEVNULL, start_new_session=True, **options)
        self.handle = process.pid
        return process

    def members(self):
        if not self.handle:
            raise RuntimeError('Cannot inspect a closed job')
        found = []
        for entry in Path('/proc').iterdir():
            if not entry.name.isdigit():
                continue
            try:
                # The name in parentheses can contain spaces. After it: state, parent, process group, session.
                state, _, _, session = (entry / 'stat').read_text().rpartition(')')[2].split()[:4]
            except (FileNotFoundError, ProcessLookupError):
                continue
            if int(session) == self.handle and state not in 'ZX':
                found.append(int(entry.name))
        return sorted(found)

    def close(self):
        if not self.handle:
            return self.summary
        before = self.members()
        remaining, deadline = before, time.monotonic() + 10
        while remaining and time.monotonic() < deadline:
            for pid in remaining:
                try:
                    os.kill(pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
            time.sleep(.05)
            remaining = self.members()
        if remaining:
            raise RuntimeError('Owned preview descendants did not become terminal')
        self.summary = {'membersBeforeStop': before, 'membersAfterStop': remaining, 'killOnClose': False}
        self.handle = None
        return self.summary
