import json
import re
import unicodedata
from ast import literal_eval
from configparser import ConfigParser
import os
import shutil
import tempfile
import time
from collections import deque
from queue import Empty, SimpleQueue
from threading import BoundedSemaphore, get_ident

from pynicotine.config import Config, config
from pynicotine.core import core
from pynicotine.events import events
from pynicotine.search import SearchMode
from pynicotine.shares import Scanner
from pynicotine.slskmessages import TransferRejectReason
from pynicotine.transfers import TransferStatus

_pending = deque()
_original_write = Config.write_configuration
_transfer_statuses = {}
_transfer_notes = {}
_save_due = None
_login_rejected = False
_want_connection = False
_folder_downloads = {}
_search_tokens = set()
_search_generation = 0
_search_original = ""
_search_excluded = ()
_search_deadline = None
_search_count = 0
_share_root = None
MAX_SEARCH_RESULTS = 2500


class _ThreadEventQueue:
    def __init__(self, capacity=4096):
        self._queue = SimpleQueue()
        self._slots = BoundedSemaphore(capacity)
        self._owner = get_ident()

    def put_nowait(self, item):
        if get_ident() == self._owner:
            self._queue.put_nowait((False, item))
            return
        while not self._slots.acquire(timeout=0.1):
            if not events._is_active:
                return
        self._queue.put_nowait((True, item))

    def get_nowait(self):
        bounded, item = self._queue.get_nowait()
        if bounded:
            self._slots.release()
        return item


def _safe_write(self):
    server = self.sections.get("server", {})
    login, password = server.get("login", ""), server.get("passw", "")
    try:
        server["login"] = server["passw"] = ""
        _original_write(self)
    finally:
        server["login"], server["passw"] = login, password


def _send(kind, **values):
    _pending.append(json.dumps({"kind": kind, **values}))


def _login(message):
    global _login_rejected, _want_connection
    _login_rejected = not message.success
    if _login_rejected:
        _want_connection = False
    _send("connection", state="Connected" if message.success else "Login rejected")


def _disconnect(message):
    global _want_connection
    _retire_search()
    if message.manual_disconnect:
        _want_connection = False
    if _folder_downloads:
        _folder_downloads.clear()
        _send("error", message="Folder download interrupted. Please try again.")
    state = "Login rejected" if _login_rejected else "Disconnected" if message.manual_disconnect else "Reconnecting"
    _send("connection", state=state)


def _reconnect(_message):
    if _want_connection:
        _send("connection", state="Reconnecting")
        core.connect()


def _retire_search():
    global _search_tokens, _search_deadline
    for token in tuple(_search_tokens):
        core.search.remove_search(token)
    _search_tokens.clear()
    _search_deadline = None


def _normalize_search_text(text):
    normalized = "".join(
        char if unicodedata.category(char)[0] in ("L", "N", "M") else " "
        for char in text.casefold()
    )
    return " ".join(normalized.split())


def _parse_search_query(query):
    included = []
    excluded = []
    for raw_term in query.split():
        is_excluded = raw_term.startswith("-") and len(raw_term) > 1
        term = raw_term[1:] if is_excluded else raw_term
        normalized_terms = _normalize_search_text(term).split()
        target = excluded if is_excluded else included
        target.extend(normalized_terms)
    return " ".join(included), tuple(dict.fromkeys(excluded))


def _search_variants(query):
    normalized, excluded = _parse_search_query(query)
    if not normalized:
        return (), excluded
    without_year = " ".join(token for token in normalized.split()
                            if not re.fullmatch(r"(?:18|19|20)\d{2}", token))
    variants = tuple(dict.fromkeys((normalized, without_year)))
    return tuple(variant for variant in variants if variant), excluded


def _is_excluded_search_path(path, excluded):
    if not excluded:
        return False
    path_terms = set(_normalize_search_text(path).split())
    return any(term in path_terms for term in excluded)


def _search_relevance(query, path):
    """Score a file path against the user's original query for folder ranking."""
    normalized, _excluded = _parse_search_query(query)
    query_terms = list(dict.fromkeys(normalized.split()))
    if not query_terms:
        return 0

    path_parts = path.replace("/", "\\").split("\\")
    directories = [_normalize_search_text(part) for part in path_parts[:-1]]
    folder_name = directories[-1] if directories else ""
    parent_terms = set(" ".join(directories[:-1]).split())
    folder_terms = folder_name.split()
    folder_set = set(folder_terms)
    file_terms = set(_normalize_search_text(path_parts[-1]).split())
    matched_folder = sum(term in folder_set for term in query_terms)
    matched_parent = sum(term in parent_terms for term in query_terms)
    matched_file = sum(term in file_terms for term in query_terms)
    all_in_folder = matched_folder == len(query_terms)
    all_in_directories = matched_folder + matched_parent == len(query_terms)
    phrase = " ".join(query_terms)

    if len(query_terms) == 1:
        term = query_terms[0]
        if term in folder_set:
            return 450 if re.fullmatch(r"(?:18|19|20)\d{2}", term) else 2400
        if term in parent_terms:
            return 280 if re.fullmatch(r"(?:18|19|20)\d{2}", term) else 1300
        if term in file_terms:
            return 160 if re.fullmatch(r"(?:18|19|20)\d{2}", term) else 650
        return 0

    if f" {phrase} " in f" {folder_name} ":
        base = 12000
    elif all_in_folder:
        positions = [folder_terms.index(term) for term in query_terms]
        span = max(positions) - min(positions)
        proximity = max(0, 700 - max(0, span - len(query_terms) + 1) * 120)
        ordered = 350 if positions == sorted(positions) else 0
        base = 8500 + proximity + ordered
    elif all_in_directories:
        base = 4800
    elif matched_folder:
        base = matched_folder * 420
    elif matched_parent:
        base = matched_parent * 220
    else:
        base = matched_file * 100

    if len(query_terms) > 1 and matched_folder + matched_parent + matched_file == 1:
        base = min(base, 350)
    return base


def _search_result(message):
    global _search_count
    if message.token not in _search_tokens:
        return
    remaining = MAX_SEARCH_RESULTS - _search_count
    files = []
    for item in message.public_files:
        if _is_excluded_search_path(item.path, _search_excluded):
            continue
        files.append({"path": item.path, "size": item.size, "bitrate": item.attributes.bitrate,
                      "duration": item.attributes.length, "vbr": item.attributes.vbr,
                      "sample_rate": item.attributes.sample_rate, "bit_depth": item.attributes.bit_depth,
                      "relevance": _search_relevance(_search_original, item.path)})
        if len(files) >= remaining:
            break
    _search_count += len(files)
    if files:
        _send("search_result", user=message.username, token=_search_generation, files=files,
              slot=message.slot_available, upload_speed=message.upload_speed, queued=message.num_queued_uploads)
    if _search_count >= MAX_SEARCH_RESULTS:
        _retire_search()


def _stats(download_bandwidth=0, upload_bandwidth=0, **_unused):
    _send("speed", download=download_bandwidth, upload=upload_bandwidth)


def _browse_result(message):
    folders = [{"path": path, "files": [{"path": item.path, "size": item.size} for item in files]}
               for path, files in message.public_folders]
    _send("browse", user=message.username, folders=folders)


def _browse_failed(username, *_args, **_kwargs):
    _send("browse_failed", user=username)


def _folder_contents(message):
    key = (message.username, message.folder_path)
    root = _folder_downloads.get(key)
    if root is None:
        return
    if not message.folders and message.folder_path in core.downloads._requested_folders.get(message.username, {}):
        return
    del _folder_downloads[key]
    count = 0
    for folder, files in message.folders:
        if folder != root and not folder.startswith(root + "\\"):
            continue
        destination = core.downloads.get_folder_destination(message.username, folder, root_folder_path=root)
        for item in files:
            if not item.path or "\\" in item.path or "/" in item.path:
                continue
            core.downloads.enqueue_download(message.username, folder + "\\" + item.path,
                                            folder_path=destination, size=item.size, file_attributes=item.attributes,
                                            relocate_existing=True)
            count += 1
    if count:
        _persist_downloads()
    if not count:
        _send("error", message="No files were returned for this folder.")


def _folder_failed(username, folder_path, is_offline=False):
    if _folder_downloads.pop((username, folder_path), None) is not None:
        _send("error", message="Could not load the folder. Check the connection and try again.")


def _transfer(transfer, _update_parent, direction):
    global _save_due
    key = (direction, transfer.username, transfer.virtual_path)
    status = str(transfer.status or "")
    if _transfer_statuses.get(key) != status:
        _transfer_statuses[key] = status
        if direction == "download" and _save_due is None:
            _save_due = time.monotonic() + 1
    note = _transfer_notes.get(key, "")
    if note == "Queue full. Waiting for a slot." and status != TransferStatus.QUEUED:
        _transfer_notes.pop(key, None)
        note = ""
    local_path = ""
    if direction == "download" and transfer.status == "Finished":
        local_path, exists = core.downloads.get_complete_download_file_path(
            transfer.username, transfer.virtual_path, transfer.size, transfer.folder_path)
        if not exists:
            local_path = ""
    _send("transfer", direction=direction, user=transfer.username, path=transfer.virtual_path,
          status="Banned" if note == "This user has banned you." and status == TransferStatus.PAUSED else status,
          detail=note, size=transfer.size, transferred=transfer.current_byte_offset or 0,
          speed=transfer.speed or 0, eta=transfer.time_left or 0, position=transfer.queue_position or 0,
          local_path=local_path)


def _transfer_removed(transfer, direction):
    global _save_due
    key = (direction, transfer.username, transfer.virtual_path)
    _transfer_statuses.pop(key, None)
    _transfer_notes.pop(key, None)
    if direction == "download":
        _save_due = time.monotonic() + 1
    _send("transfer_removed", direction=direction, user=transfer.username, path=transfer.virtual_path)


def _upload_denied(message):
    transfer = core.downloads.transfers.get((message.username, message.file_path))
    if transfer is None or transfer.status in (TransferStatus.CANCELLED, TransferStatus.FINISHED):
        return
    reason = message.reason or ""
    key = ("download", message.username, message.file_path)
    if reason in (TransferRejectReason.TOO_MANY_FILES, TransferRejectReason.TOO_MANY_MEGABYTES) or reason.startswith("User limit of"):
        _transfer_notes[key] = "Queue full. Waiting for a slot."
    elif reason.casefold().startswith("banned"):
        _transfer_notes[key] = "This user has banned you."
        core.downloads.abort_downloads({transfer: None}, status=TransferStatus.PAUSED)
    else:
        _transfer_notes.pop(key, None)
    _transfer(transfer, False, "download")


class _ScannerPipe:
    def __init__(self):
        self.queue = SimpleQueue()

    def send(self, value):
        self.queue.put(value)

    def close(self):
        self.queue.put(None)

    def recv(self):
        value = self.queue.get()
        if value is None:
            raise EOFError
        return value


class _CompletedScanner:
    def join(self):
        pass


def _initialize_empty_shares():
    shares = core.shares
    pipe = _ScannerPipe()
    scanner = Scanner(pipe, shares.get_shared_folders(), shares.share_db_paths, init=True, rescan=True,
                      share_filters=config.sections["transfers"]["share_filters"])
    scanner.run()
    successful = shares._process_scanner(_CompletedScanner(), pipe)
    events.emit("shares-ready", successful)
    return successful


def initialize(config_dir, data_dir, download_dir):
    global _save_due, _login_rejected, _want_connection, _search_tokens, _search_generation
    global _search_original, _search_excluded, _search_deadline, _search_count, _share_root
    _search_tokens.clear()
    _search_generation = 0
    _search_original = ""
    _search_excluded = ()
    _search_deadline = None
    _search_count = 0
    _share_root = os.path.join(os.path.dirname(config_dir), "shares")
    _pending.clear()
    _transfer_statuses.clear()
    _transfer_notes.clear()
    _folder_downloads.clear()
    _save_due = None
    _login_rejected = False
    _want_connection = False
    events._thread_events = _ThreadEventQueue()
    os.makedirs(config_dir, exist_ok=True)
    os.makedirs(data_dir, exist_ok=True)
    os.makedirs(download_dir, exist_ok=True)
    Config.write_configuration = _safe_write
    config.set_config_file(os.path.join(config_dir, "config"))
    config.set_data_folder(data_dir)
    core.init_components(enabled_components={
        "network_thread", "shares", "users", "notifications", "network_filter", "statistics", "search",
        "downloads", "uploads", "userbrowse", "buddies", "pluginhandler"
    }, isolated_mode=True)
    events.disconnect("server-reconnect", core._server_reconnect)
    config.sections["transfers"]["downloaddir"] = download_dir
    config.sections["transfers"]["incompletedir"] = os.path.join(data_dir, "incomplete")
    for name, callback in (("server-login", _login), ("server-disconnect", _disconnect), ("server-reconnect", _reconnect),
                           ("file-search-response", _search_result), ("set-connection-stats", _stats),
                           ("shared-file-list-response", _browse_result), ("shared-file-list-failed", _browse_failed),
                           ("upload-denied", _upload_denied), ("folder-contents-response", _folder_contents),
                           ("folder-contents-failed", _folder_failed)):
        events.connect(name, callback)
    events.connect("update-download", lambda transfer, parent: _transfer(transfer, parent, "download"))
    events.connect("update-upload", lambda transfer, parent: _transfer(transfer, parent, "upload"))
    events.connect("abort-download", lambda transfer, _status, parent: _transfer(transfer, parent, "download"))
    events.connect("abort-upload", lambda transfer, _status, parent: _transfer(transfer, parent, "upload"))
    events.connect("clear-download", lambda transfer, _parent: _transfer_removed(transfer, "download"))
    events.connect("clear-upload", lambda transfer, _parent: _transfer_removed(transfer, "upload"))
    core.cli_rescanning = True
    core.start()
    if not _initialize_empty_shares():
        raise RuntimeError("Unable to initialize shared files")
    for direction, manager in (("download", core.downloads), ("upload", core.uploads)):
        for transfer in manager.transfers.values():
            _transfer(transfer, False, direction)
    _send("connection", state="Disconnected")
    _cleanup_share_snapshots({os.path.realpath(path) for _, path in config.sections["transfers"]["shared"]})


def _persist_downloads():
    global _save_due
    manager = core.downloads
    temp_path = None
    try:
        if not manager._allow_saving_transfers:
            raise OSError("Download queue is not ready to save")
        directory = os.path.dirname(manager.transfers_file_path)
        os.makedirs(directory, exist_ok=True)
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=directory, delete=False) as handle:
            temp_path = handle.name
            manager._save_transfers_callback(handle)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp_path, manager.transfers_file_path)
        temp_path = None
        directory_fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(directory_fd)
        finally:
            os.close(directory_fd)
        _save_due = None
        return True
    except OSError:
        _save_due = time.monotonic() + 5
        _send("error", message="Could not save downloads. Check available storage.")
        return False
    finally:
        if temp_path is not None:
            try:
                os.unlink(temp_path)
            except OSError:
                pass


def poll():
    global _save_due
    if len(_pending) < 128:
        for _ in range(128):
            try:
                event_name, args, kwargs = events._thread_events.get_nowait()
            except Empty:
                break
            events.emit(event_name, *args, **kwargs)
            if len(_pending) >= 128:
                break
    if _search_deadline is not None and time.monotonic() >= _search_deadline:
        _retire_search()
    if _save_due is not None and time.monotonic() >= _save_due:
        _persist_downloads()
    return [_pending.popleft() for _ in range(min(len(_pending), 128))]


def connect(username, password):
    global _login_rejected, _want_connection
    _login_rejected = False
    _want_connection = True
    config.sections["server"]["login"] = username
    config.sections["server"]["passw"] = password
    _send("connection", state="Connecting")
    core.connect()


def disconnect():
    global _login_rejected, _want_connection
    _login_rejected = False
    _want_connection = False
    core.disconnect()
    _send("connection", state="Disconnected")


def search(query):
    global _search_generation, _search_original, _search_excluded, _search_deadline, _search_count
    _retire_search()
    variants, _search_excluded = _search_variants(query)
    _search_original = query
    _search_generation += 1
    if not variants:
        _send("error", message="Enter a search term before any exclusions.")
        return
    for variant in variants:
        core.search.do_search(variant, SearchMode.GLOBAL, switch_page=False)
        _search_tokens.add(core.search._token)
    _search_deadline = time.monotonic() + 30
    _search_count = 0
    _send("search_started", token=_search_generation)


def download(user, path, size):
    folder = path.rpartition("\\")[0]
    destination = core.downloads.get_folder_destination(user, folder) if folder else None
    core.downloads.enqueue_download(user, path, folder_path=destination, size=int(size))
    _persist_downloads()


def download_folder(user, path, root):
    key = (user, path)
    if key in _folder_downloads:
        return
    _folder_downloads[key] = root
    core.downloads.request_folder(user, path)


def transfer_action(direction, user, path, action, persist=True):
    if action in ("retry", "cancel"):
        _transfer_notes.pop((direction, user, path), None)
    manager = core.downloads if direction == "download" else core.uploads
    transfer = manager.transfers.get((user, path))
    if transfer is None:
        raise ValueError("Transfer is no longer available")
    if action == "remove":
        if direction == "download":
            manager.clear_downloads({transfer: None})
            _persist_downloads()
        else:
            manager.clear_uploads({transfer: None}, denied_message=TransferRejectReason.CANCELLED)
        return
    if action == "pause":
        if direction == "download":
            manager.abort_downloads({transfer: None}, status=TransferStatus.PAUSED)
        else:
            manager.abort_uploads({transfer: None}, status=TransferStatus.PAUSED)
    elif action == "cancel":
        if direction == "download":
            manager.abort_downloads({transfer: None}, status=TransferStatus.CANCELLED)
        else:
            manager.abort_uploads({transfer: None}, status=TransferStatus.CANCELLED, denied_message=TransferRejectReason.CANCELLED)
    elif action == "retry":
        if direction == "download":
            manager.retry_download(transfer)
        else:
            manager.retry_upload(transfer)
    if manager.transfers.get((user, path)) is transfer:
        _transfer(transfer, False, direction)
    if direction == "download" and persist:
        _persist_downloads()


def transfer_group_action(direction, user, folder, action):
    manager = core.downloads if direction == "download" else core.uploads
    transfers = [transfer for transfer in manager.transfers.values()
                 if transfer.username == user and transfer.virtual_path.rpartition("\\")[0] == folder]
    if action == "remove":
        _clear_transfers(direction, transfers)
        return
    for transfer in transfers:
        if manager.transfers.get((user, transfer.virtual_path)) is not transfer:
            continue
        status = transfer.status
        banned = _transfer_notes.get((direction, user, transfer.virtual_path)) == "This user has banned you."
        if status == TransferStatus.FINISHED:
            continue
        if action == "resume" and status == TransferStatus.PAUSED and not banned:
            transfer_action(direction, user, transfer.virtual_path, "retry", persist=False)
        elif action == "retry" and (banned or (status not in (TransferStatus.TRANSFERRING, TransferStatus.PAUSED, TransferStatus.GETTING_STATUS)
                                             and not status.startswith("Queued"))):
            transfer_action(direction, user, transfer.virtual_path, "retry", persist=False)
        elif action == "pause" and status not in (TransferStatus.PAUSED, TransferStatus.CANCELLED):
            transfer_action(direction, user, transfer.virtual_path, "pause", persist=False)
        elif action == "cancel" and status != TransferStatus.CANCELLED:
            transfer_action(direction, user, transfer.virtual_path, "cancel", persist=False)
    if direction == "download":
        _persist_downloads()


def _clear_transfers(direction, transfers):
    selected = dict.fromkeys(transfers)
    if direction == "download":
        core.downloads.clear_downloads(selected)
        _persist_downloads()
    else:
        core.uploads.clear_uploads(selected, denied_message=TransferRejectReason.CANCELLED)


def clear_queue(direction, completed_only):
    manager = core.downloads if direction == "download" else core.uploads
    _clear_transfers(direction, [transfer for transfer in manager.transfers.values()
                                if completed_only != "true" or transfer.status == TransferStatus.FINISHED])


def browse(user):
    # Only the browse currently shown by Lozenge needs a retained core record.
    core.userbrowse.remove_all_users()
    core.userbrowse.browse_user(user, new_request=True)


def cancel_browse(user):
    core.userbrowse.remove_user(user)


def set_limits(download_limit, upload_limit):
    for name, value in (("download", int(download_limit)), ("upload", int(upload_limit))):
        config.sections["transfers"][f"{name}limit"] = value
        config.sections["transfers"][f"use_{name}_speed_limit"] = "primary" if value else "unlimited"
    core.downloads.update_transfer_limits()
    core.uploads.update_transfer_limits()
    config.write_configuration()


def _cleanup_share_snapshots(keep):
    if not os.path.isdir(_share_root):
        return
    for name in os.listdir(_share_root):
        path = os.path.join(_share_root, name)
        if os.path.isdir(path) and not os.path.islink(path) and os.path.realpath(path) not in keep:
            try:
                shutil.rmtree(path)
            except OSError:
                _send("error", message="Could not remove an obsolete shared folder copy.")


def set_share(folder):
    previous = config.sections["transfers"]["shared"]
    if folder and (os.path.dirname(os.path.realpath(folder)) != os.path.realpath(_share_root)
                   or not os.path.isdir(folder)):
        _send("share_failed", message="Invalid shared folder copy")
        return
    try:
        core.shares.close_shares(core.shares.share_dbs)
        config.sections["transfers"]["shared"] = [("Shared", folder)] if folder else []
        if not _initialize_empty_shares():
            raise RuntimeError("Unable to scan the shared folder")
        config.write_configuration()
        # Upstream reports write errors to its log. Verify the committed share list
        # before deleting any old snapshot.
        saved = ConfigParser(interpolation=None)
        with open(config.config_file_path, encoding="utf-8") as handle:
            saved.read_file(handle)
        if literal_eval(saved.get("transfers", "shared")) != config.sections["transfers"]["shared"]:
            raise OSError("Could not save shared folder configuration")
    except Exception as error:
        config.sections["transfers"]["shared"] = previous
        _initialize_empty_shares()
        config.write_configuration()
        if folder and all(path != folder for _, path in previous):
            shutil.rmtree(folder, ignore_errors=True)
        _send("share_failed", message=str(error))
        return
    _send("share_ready")
    _cleanup_share_snapshots({os.path.realpath(folder)} if folder else set())


def shutdown():
    core.quit()
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline and events._is_active:
        events.process_thread_events()
        time.sleep(0.1)
    if events._is_active:
        raise RuntimeError("Nicotine+ shutdown timed out")
    if events._scheduler_thread is not None:
        events._scheduler_thread.join(timeout=1)
        if events._scheduler_thread.is_alive():
            raise RuntimeError("Nicotine+ scheduler did not stop")
    config.sections["server"]["login"] = config.sections["server"]["passw"] = ""
