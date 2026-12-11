import os
import subprocess
import sys
import tempfile
import unittest


class BridgeRestartTests(unittest.TestCase):
    def test_download_completion_keeps_core_running(self):
        script = """
import os
import sys
import bridge
from pynicotine.transfers import Transfer

root = sys.argv[1]
paths = [os.path.join(root, name) for name in ('config', 'data', 'downloads')]
bridge.initialize(*paths)
folder = os.path.join(paths[2], 'album')
os.makedirs(folder)
incomplete = os.path.join(root, 'incomplete')
with open(incomplete, 'wb') as handle:
    handle.write(b'test')
transfer = Transfer(username='peer', virtual_path='Music\\\\album\\\\track.txt', folder_path=folder, size=4)
transfer.file_handle = open(incomplete, 'rb')
bridge.core.downloads.transfers[transfer.username + transfer.virtual_path] = transfer
queued = [Transfer(username='peer', virtual_path=f'Music\\\\album\\\\queued-{number}.txt',
                   folder_path=folder, size=4) for number in range(100)]
for item in queued:
    bridge.core.downloads.transfers[item.username + item.virtual_path] = item
    bridge.core.downloads.queued_users[item.username][item.virtual_path] = item
bridge.events.emit('thread-callback', bridge.core.downloads._finish_transfer, transfer)
assert transfer.status == 'Finished'
assert bridge.events._is_active
assert bridge.core.downloads._allow_saving_transfers
assert len(bridge.core.downloads.queued_users['peer']) == 100
assert os.path.isfile(os.path.join(folder, 'track.txt'))
bridge.shutdown()
"""
        with tempfile.TemporaryDirectory() as root:
            subprocess.run([sys.executable, "-c", script, root], check=True, timeout=30, env=os.environ.copy())

    def test_core_can_restart_in_same_process(self):
        script = """
import os
import sys
import bridge

root = sys.argv[1]
paths = [os.path.join(root, name) for name in ('config', 'data', 'downloads')]
for _ in range(2):
    bridge.initialize(*paths)
    assert any('Disconnected' in event for event in bridge.poll())
    bridge.shutdown()
"""
        with tempfile.TemporaryDirectory() as root:
            subprocess.run([sys.executable, "-c", script, root], check=True, timeout=30, env=os.environ.copy())

    def test_queued_download_survives_abrupt_process_exit(self):
        script = """
import os
import sys
import bridge
root, mode = sys.argv[1:]
paths = [os.path.join(root, name) for name in ('config', 'data', 'downloads')]
bridge.initialize(*paths)
if mode == 'write':
    bridge.download('offline-peer', 'Music\\\\track.flac', 123)
    os._exit(0)
assert any(transfer.username == 'offline-peer' for transfer in bridge.core.downloads.transfers.values())
bridge.shutdown()
"""
        with tempfile.TemporaryDirectory() as root:
            for mode in ("write", "read"):
                subprocess.run([sys.executable, "-c", script, root, mode], check=True, timeout=30, env=os.environ.copy())


if __name__ == "__main__":
    unittest.main()
