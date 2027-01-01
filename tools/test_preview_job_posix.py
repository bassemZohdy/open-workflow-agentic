"""The Linux process family of the observability preview, with real processes."""
import subprocess
import sys
import time
import unittest

from preview_job_posix import OwnedJob

SLEEP = [sys.executable, '-c', 'import time; time.sleep(60)']
PARENT = [sys.executable, '-c', 'import subprocess, sys, time; subprocess.Popen(sys.argv[2:]); time.sleep(float(sys.argv[1]))']


@unittest.skipUnless(sys.platform.startswith('linux'), 'Linux only')
class OwnedJobTest(unittest.TestCase):
    def check(self, parent_lives):
        unrelated = subprocess.Popen(SLEEP)
        job = OwnedJob()
        try:
            leader = job.start([*PARENT, '60' if parent_lives else '0', *SLEEP],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            if not parent_lives:
                leader.wait(timeout=10)
            expected = 2 if parent_lives else 1
            deadline = time.monotonic() + 10
            while len(job.members()) != expected and time.monotonic() < deadline:
                time.sleep(.05)
            members = job.members()
            self.assertEqual(expected, len(members))
            self.assertNotIn(unrelated.pid, members)
            summary = job.close()
            self.assertEqual((members, []), (summary['membersBeforeStop'], summary['membersAfterStop']))
            leader.wait(timeout=10)
            self.assertIsNone(unrelated.poll(), 'an unrelated process was stopped')
            self.assertEqual(summary, job.close())
        finally:
            job.close()
            unrelated.kill()
            unrelated.wait()

    def test_child_and_grandchild_are_stopped(self):
        self.check(parent_lives=True)

    def test_a_grandchild_whose_parent_has_ended_is_stopped(self):
        self.check(parent_lives=False)


if __name__ == '__main__':
    unittest.main()
