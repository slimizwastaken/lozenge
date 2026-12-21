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
bridge.core.downloads.transfers[(transfer.username, transfer.virtual_path)] = transfer
queued = [Transfer(username='peer', virtual_path=f'Music\\\\album\\\\queued-{number}.txt',
                   folder_path=folder, size=4) for number in range(100)]
for item in queued:
    bridge.core.downloads.transfers[(item.username, item.virtual_path)] = item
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

    def test_transfer_identity_completion_and_clear_queue(self):
        script = r"""
import json
import os
import sys
import bridge
from pynicotine.transfers import TransferStatus

root = sys.argv[1]
paths = [os.path.join(root, name) for name in ('config', 'data', 'downloads')]
bridge.initialize(*paths)
os.makedirs(os.path.join(paths[2], 'Music'))
with open(os.path.join(paths[2], 'Music', 'track.flac'), 'wb') as handle:
    handle.write(b'old!')
bridge.download('alice', r'BMusic\track.flac', 4)
bridge.download('aliceB', r'Music\track.flac', 4)
manager = bridge.core.downloads
assert len(manager.transfers) == 2
transfer = manager.transfers[('aliceB', r'Music\track.flac')]
assert transfer.status != TransferStatus.FINISHED
incomplete = os.path.join(root, 'incomplete-file')
with open(incomplete, 'wb') as handle:
    handle.write(b'new!')
transfer.file_handle = open(incomplete, 'rb')
manager._finish_transfer(transfer)
assert transfer.completed_path.endswith('track (1).flac'), transfer.completed_path
assert open(transfer.completed_path, 'rb').read() == b'new!'
assert any(json.loads(event).get('local_path') == transfer.completed_path for event in bridge.poll())
bridge.shutdown()
bridge.initialize(*paths)
manager = bridge.core.downloads
transfer = manager.transfers[('aliceB', r'Music\track.flac')]
assert manager.get_complete_download_file_path(transfer.username, transfer.virtual_path, 4, transfer.folder_path)[0] == transfer.completed_path
bridge.clear_queue('download', 'true')
assert len(manager.transfers) == 1
assert os.path.isfile(transfer.completed_path)
assert any(json.loads(event)['kind'] == 'transfer_removed' for event in bridge.poll())
bridge.clear_queue('download', 'false')
assert not manager.transfers
bridge.shutdown()
bridge.initialize(*paths)
assert not bridge.core.downloads.transfers
bridge.shutdown()
"""
        with tempfile.TemporaryDirectory() as root:
            subprocess.run([sys.executable, "-c", script, root], check=True, timeout=30, env=os.environ.copy())

    def test_cancelled_folder_rejects_late_peer_requests_until_retry(self):
        script = r"""
import os
import sys
from types import SimpleNamespace
import bridge
from pynicotine.transfers import TransferStatus

root = sys.argv[1]
paths = [os.path.join(root, name) for name in ('config', 'data', 'downloads')]
bridge.initialize(*paths)
user = 'peer'
folder = r'Music\Album'
files = [folder + r'\track1.flac', folder + r'\track2.flac']
for path in files:
    bridge.download(user, path, 4)
manager = bridge.core.downloads
bridge.transfer_group_action('download', user, folder, 'cancel')
for path in files:
    transfer = manager.transfers[(user, path)]
    assert transfer.status == TransferStatus.CANCELLED
    assert path not in manager.failed_users.get(user, {})
    response = manager._transfer_request_downloads(SimpleNamespace(username=user, file_path=path, file_size=4, token=15))
    assert not response.allowed
    bridge._upload_denied(SimpleNamespace(username=user, file_path=path, reason="Banned"))
    assert transfer.status == TransferStatus.CANCELLED
bridge.shutdown()
bridge.initialize(*paths)
manager = bridge.core.downloads
for path in files:
    assert manager.transfers[(user, path)].status == TransferStatus.CANCELLED
    response = manager._transfer_request_downloads(SimpleNamespace(username=user, file_path=path, file_size=4, token=16))
    assert not response.allowed
bridge.transfer_group_action('download', user, folder, 'retry')
for path in files:
    assert manager.transfers[(user, path)].status != TransferStatus.CANCELLED
    assert path in manager.failed_users.get(user, {})
bridge.shutdown()
"""
        with tempfile.TemporaryDirectory() as root:
            subprocess.run([sys.executable, "-c", script, root], check=True, timeout=30, env=os.environ.copy())

    def test_single_track_and_folder_download_share_the_destination(self):
        script = r"""
import os
import sys
from types import SimpleNamespace
import bridge
from pynicotine.slskmessages import FileAttributes

root = sys.argv[1]
paths = [os.path.join(root, name) for name in ('config', 'data', 'downloads')]
bridge.initialize(*paths)
user = 'peer'
folder = r'Music\Album'
manager = bridge.core.downloads
legacy_path = folder + r'\legacy.flac'
single_path = folder + r'\single.flac'
manager.enqueue_download(user, legacy_path, size=4)
bridge.download(user, single_path, 4)
destination = os.path.join(paths[2], 'Album')
assert manager.transfers[(user, single_path)].folder_path == destination
bridge._folder_downloads[(user, folder)] = folder
files = [SimpleNamespace(path=name, size=4, attributes=FileAttributes()) for name in ('legacy.flac', 'single.flac', 'other.flac')]
bridge._folder_contents(SimpleNamespace(username=user, folder_path=folder, folders=[(folder, files)]))
assert len(manager.transfers) == 3
assert all(transfer.folder_path == destination for transfer in manager.transfers.values())
bridge.shutdown()
bridge.initialize(*paths)
assert all(transfer.folder_path == destination for transfer in bridge.core.downloads.transfers.values())
bridge.shutdown()
"""
        with tempfile.TemporaryDirectory() as root:
            subprocess.run([sys.executable, "-c", script, root], check=True, timeout=30, env=os.environ.copy())

    def test_search_retirement_and_share_snapshot_replacement(self):
        script = """
import os
import sys
import bridge

root = sys.argv[1]
paths = [os.path.join(root, name) for name in ('config', 'data', 'downloads')]
bridge.initialize(*paths)
for i in range(20):
    bridge.search(f'query {i}')
assert len(bridge.core.search.searches) == 1
bridge._search_deadline = 0
bridge.poll()
assert not bridge.core.search.searches
shares = os.path.join(root, 'shares')
first, second = [os.path.join(shares, name) for name in ('first', 'second')]
os.makedirs(first)
bridge.set_share(first)
assert bridge.config.sections['transfers']['shared'] == [('Shared', first)]
os.makedirs(second)
bridge.set_share(second)
assert not os.path.exists(first)
assert os.path.isdir(second)
bridge.set_share('')
assert not bridge.config.sections['transfers']['shared']
assert not os.path.exists(second)
bridge.shutdown()
bridge.initialize(*paths)
assert not bridge.config.sections['transfers']['shared']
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
