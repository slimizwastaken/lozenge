import json
import os
import tempfile
import struct
import zlib
from queue import SimpleQueue
from threading import Event, Thread
import unittest
from types import SimpleNamespace
from unittest.mock import Mock, patch

import bridge
from pynicotine.transfers import TransferStatus
from pynicotine.slskmessages import FileSearchResponse, MessageParser, SharedFileListResponse


class Transfer(SimpleNamespace):
    __hash__ = object.__hash__


class BridgeTests(unittest.TestCase):
    def setUp(self):
        bridge._pending.clear()
        bridge._transfer_notes.clear()
        bridge._transfer_statuses.clear()
        bridge._folder_downloads.clear()
        bridge._save_due = None
        bridge._login_rejected = False
        bridge._want_connection = False
        self.transfer = Transfer(username="peer", virtual_path="Music\\track.flac", status=TransferStatus.QUEUED,
                                        size=100, current_byte_offset=20, speed=0, time_left=0, queue_position=0)
        self.downloads = SimpleNamespace(transfers={("peer", "Music\\track.flac"): self.transfer}, abort_downloads=self.abort)
        self.core = SimpleNamespace(downloads=self.downloads)

    def abort(self, transfers, status):
        for transfer in transfers:
            transfer.status = status

    def message(self, reason):
        return SimpleNamespace(username="peer", file_path="Music\\track.flac", reason=reason)

    def event(self):
        return json.loads(bridge._pending[-1])

    def test_peer_file_and_folder_counts_are_bounded(self):
        header = struct.pack("<I", 4) + b"peer" + struct.pack("<II", 42, 2501)
        parser = MessageParser(memoryview(zlib.compress(header)), allowed_ids={42})
        with self.assertRaisesRegex(ValueError, "Too many files"):
            FileSearchResponse.unpack(parser)
        parser = MessageParser(memoryview(zlib.compress(struct.pack("<I", 10001))))
        with self.assertRaisesRegex(ValueError, "Too many folders"):
            SharedFileListResponse.unpack(parser)

    def test_full_queue_stays_queued_with_explanation(self):
        with patch.object(bridge, "core", self.core):
            bridge._upload_denied(self.message("Too many files"))
        self.assertEqual(self.event()["status"], "Queued")
        self.assertEqual(self.event()["detail"], "Queue full. Waiting for a slot.")

    def test_ban_pauses_and_explains_without_automatic_retry(self):
        with patch.object(bridge, "core", self.core):
            bridge._upload_denied(self.message("Banned (private shares)"))
        self.assertEqual(self.transfer.status, TransferStatus.PAUSED)
        self.assertEqual(self.event()["status"], "Banned")
        self.assertEqual(self.event()["detail"], "This user has banned you.")

    def test_manual_disconnect_and_rejection_are_not_reconnects(self):
        bridge._disconnect(SimpleNamespace(manual_disconnect=False))
        self.assertEqual(self.event()["state"], "Reconnecting")
        bridge._disconnect(SimpleNamespace(manual_disconnect=True))
        self.assertEqual(self.event()["state"], "Disconnected")
        bridge._login(SimpleNamespace(success=False))
        bridge._disconnect(SimpleNamespace(manual_disconnect=True))
        self.assertEqual(self.event()["state"], "Login rejected")

    def test_status_change_schedules_download_persistence(self):
        with patch.object(bridge, "core", self.core), patch.object(bridge.time, "monotonic", return_value=10):
            bridge._transfer(self.transfer, False, "download")
        self.assertEqual(bridge._save_due, 11)

    def test_poll_limits_work_and_preserves_remaining_events(self):
        queued = SimpleQueue()
        for number in range(300):
            queued.put(("test", (number,), {}))
        fake_events = SimpleNamespace(_thread_events=queued, emit=lambda _name, number: bridge._send("test", number=number))
        with patch.object(bridge, "events", fake_events):
            batches = [bridge.poll(), bridge.poll(), bridge.poll()]
        self.assertEqual([len(batch) for batch in batches], [128, 128, 44])
        self.assertEqual([json.loads(item)["number"] for batch in batches for item in batch], list(range(300)))

    def test_full_upstream_queue_applies_backpressure_without_dropping(self):
        queued = bridge._ThreadEventQueue(capacity=1)
        first_added = Event()
        second_added = Event()

        def produce():
            queued.put_nowait("first")
            first_added.set()
            queued.put_nowait("second")
            second_added.set()

        with patch.object(bridge, "events", SimpleNamespace(_is_active=True)):
            producer = Thread(target=produce)
            producer.start()
            self.assertTrue(first_added.wait(1))
            self.assertFalse(second_added.wait(0.1))
            self.assertEqual(queued.get_nowait(), "first")
            self.assertTrue(second_added.wait(1))
            self.assertEqual(queued.get_nowait(), "second")
            producer.join(1)
        self.assertFalse(producer.is_alive())

    def test_failed_queue_save_keeps_previous_file_and_reports_error(self):
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, "downloads.json")
            with open(path, "w", encoding="utf-8") as handle:
                handle.write("old queue")
            downloads = SimpleNamespace(_allow_saving_transfers=True, transfers_file_path=path,
                                        _save_transfers_callback=lambda handle: handle.write("new queue"))
            with patch.object(bridge, "core", SimpleNamespace(downloads=downloads)), patch.object(bridge.os, "replace", side_effect=OSError("disk full")):
                self.assertFalse(bridge._persist_downloads())
            with open(path, encoding="utf-8") as handle:
                self.assertEqual(handle.read(), "old queue")
            self.assertEqual(self.event()["kind"], "error")
            self.assertIsNotNone(bridge._save_due)

    def test_pending_reconnect_respects_manual_disconnect(self):
        core = SimpleNamespace(connect=Mock())
        with patch.object(bridge, "core", core):
            bridge._reconnect(None)
            core.connect.assert_not_called()
            bridge._want_connection = True
            bridge._reconnect(None)
            core.connect.assert_called_once()

    def test_folder_response_enqueues_files_and_preserves_subfolders(self):
        downloads = SimpleNamespace(
            _requested_folders={},
            get_folder_destination=Mock(side_effect=lambda user, folder, root_folder_path: "/downloads/" + folder.replace("Music\\", "").replace("\\", "/")),
            enqueue_download=Mock(),
        )
        song = SimpleNamespace(path="song.flac", size=123, attributes="metadata")
        nested_song = SimpleNamespace(path="other.flac", size=456, attributes="metadata")
        message = SimpleNamespace(username="peer", folder_path="Music\\Album", folders=[
            ("Music\\Album", [song]), ("Music\\Album\\Disc 2", [nested_song]),
            ("Music\\Unrelated", [song]),
        ])
        bridge._folder_downloads[("peer", message.folder_path)] = message.folder_path
        with patch.object(bridge, "core", SimpleNamespace(downloads=downloads)), patch.object(bridge, "_persist_downloads"):
            bridge._folder_contents(message)
        self.assertEqual(downloads.enqueue_download.call_count, 2)
        downloads.enqueue_download.assert_any_call("peer", "Music\\Album\\song.flac", folder_path="/downloads/Album", size=123, file_attributes="metadata", relocate_existing=True)
        downloads.enqueue_download.assert_any_call("peer", "Music\\Album\\Disc 2\\other.flac", folder_path="/downloads/Album/Disc 2", size=456, file_attributes="metadata", relocate_existing=True)

    def test_empty_folder_waits_for_nicotine_legacy_retry(self):
        message = SimpleNamespace(username="peer", folder_path="Music\\Album", folders=[])
        bridge._folder_downloads[("peer", message.folder_path)] = message.folder_path
        downloads = SimpleNamespace(_requested_folders={"peer": {message.folder_path: object()}})
        with patch.object(bridge, "core", SimpleNamespace(downloads=downloads)):
            bridge._folder_contents(message)
        self.assertIn(("peer", message.folder_path), bridge._folder_downloads)


if __name__ == "__main__":
    unittest.main()
