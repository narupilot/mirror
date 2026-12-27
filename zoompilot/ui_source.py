"""Bounded raw framebuffer handoff from the ZoomPilot UI process.

The renderer callback only snapshots a bounded RGBA buffer into a one-frame
mailbox. A worker thread writes the typed frame over a private AF_UNIX
stream socket to the receiver. This module does not encode video or use IP.

The raylib CPU screen has bottom-up RGBA rows. Screen snapshots are copied
top-down for the video encoder; raw RGBA input is already top-down.
Capture timestamps use the host MONOTONIC_NS domain. They are only compared
against that same domain locally; do not compare them with BOOTTIME camera or
driver streams.
"""

from __future__ import annotations

from dataclasses import dataclass
import socket
import select
import os
import stat
import threading
import time
from pathlib import Path
from typing import Callable, Protocol

try:
    from comma.media_contract import (
        MAX_IPC_PAYLOAD, CapturedFrame, ClockDomain,
        IPC_HEADER_SIZE, decode_ipc_message, encode_ipc_header,
    )
except ModuleNotFoundError:  # Installed beside the renderer hook on AGNOS.
    try:
        from .zoompilot_media_contract import (
            MAX_IPC_PAYLOAD, CapturedFrame, ClockDomain,
            IPC_HEADER_SIZE, decode_ipc_message, encode_ipc_header,
        )
    except ImportError:
        from zoompilot_media_contract import (
            MAX_IPC_PAYLOAD, CapturedFrame, ClockDomain,
            IPC_HEADER_SIZE, decode_ipc_message, encode_ipc_header,
        )


_RGBA_CHANNELS = 4
_CAPTURE_PERIOD_NS = 50_000_000


@dataclass(frozen=True)
class UiSourceStats:
    offered: int
    overwritten: int
    rejected: int
    stale: int
    sent: int
    send_errors: int
    read_errors: int


class _FrameMailbox:
    """One-slot mailbox with nonblocking publication and consumption."""

    def __init__(self, *, max_age_ns: int, clock_ns: Callable[[], int],
                 initially_active: bool = True) -> None:
        if max_age_ns <= 0:
            raise ValueError("frame age limit must be positive")
        self._max_age_ns = max_age_ns
        self._clock_ns = clock_ns
        self._lock = threading.Lock()
        self._available = threading.Condition(self._lock)
        self._latest: CapturedFrame | None = None
        self._active = initially_active
        self._sequence = 0
        self._offered = 0
        self._overwritten = 0
        self._rejected = 0
        self._stale = 0
        self._sent = 0
        self._send_errors = 0
        self._read_errors = 0

    def offer_screen(self, screen) -> bool:
        """Copy one uint8 RGBA screen into owned bytes; return immediately if busy."""
        try:
            shape = screen.shape
            dtype = str(screen.dtype)
            if (len(shape) != 3 or shape[2] != _RGBA_CHANNELS or dtype != "uint8"):
                self._rejected += 1
                return False
            height, width = int(shape[0]), int(shape[1])
            if width < 1 or height < 1:
                self._rejected += 1
                return False
            byte_count = width * height * _RGBA_CHANNELS
            if byte_count > MAX_IPC_PAYLOAD:
                self._rejected += 1
                return False
            captured_at_ns = self._clock_ns()
            # raylib_nb.cpu.screen() exposes bottom-up RGBA rows. Reverse
            # whole rows so that the single owned copy can use a memcpy per
            # row rather than iterating through each channel in a strided view.
            try:
                view = memoryview(screen)
            except TypeError:
                view = None
            if view is not None and view.c_contiguous:
                rows = view.cast("B").cast("B", shape=(height, width * _RGBA_CHANNELS))
                pixels = rows[::-1].tobytes()
            else:
                pixels = screen[::-1].tobytes(order="C")
            if not isinstance(pixels, bytes) or len(pixels) != byte_count:
                self._rejected += 1
                return False
            return self._store_owned(pixels, width, height, captured_at_ns)
        except (AttributeError, TypeError, ValueError, BufferError):
            self._rejected += 1
            return False

    def offer_rgba(self, pixels, *, width: int, height: int,
                   captured_at_ns: int | None = None) -> bool:
        """Bounded raw RGBA input API, useful to renderer hooks and tests."""
        if (not isinstance(width, int) or isinstance(width, bool) or width < 1
                or not isinstance(height, int) or isinstance(height, bool) or height < 1):
            self._rejected += 1
            return False
        byte_count = width * height * _RGBA_CHANNELS
        if byte_count > MAX_IPC_PAYLOAD:
            self._rejected += 1
            return False
        try:
            view = memoryview(pixels)
            if view.nbytes != byte_count:
                self._rejected += 1
                return False
            owned = bytes(view.cast("B"))
            timestamp = self._clock_ns() if captured_at_ns is None else captured_at_ns
            if (not isinstance(timestamp, int) or isinstance(timestamp, bool)
                    or timestamp <= 0):
                self._rejected += 1
                return False
            return self._store_owned(owned, width, height, timestamp)
        except (TypeError, ValueError, BufferError):
            self._rejected += 1
            return False

    def _store_owned(self, pixels: bytes, width: int, height: int, timestamp: int) -> bool:
        if not self._lock.acquire(blocking=False):
            self._rejected += 1
            return False
        try:
            if not self._active:
                self._rejected += 1
                return False
            self._sequence += 1
            frame = CapturedFrame(
                feed_id="ui",
                sequence=self._sequence,
                captured_at_ns=timestamp,
                clock_domain=ClockDomain.MONOTONIC_NS,
                width=width,
                height=height,
                payload=pixels,
            )
            if self._latest is not None:
                self._overwritten += 1
            self._latest = frame
            self._offered += 1
            self._available.notify()
            return True
        finally:
            self._lock.release()

    def take_latest(self) -> CapturedFrame | None:
        """Return a fresh frame without blocking; discard stale/future timestamps."""
        if not self._lock.acquire(blocking=False):
            return None
        try:
            if not self._active:
                self._latest = None
                return None
            frame = self._latest
            self._latest = None
            if frame is None:
                return None
            age_ns = self._clock_ns() - frame.captured_at_ns
            if age_ns < 0 or age_ns > self._max_age_ns:
                self._stale += 1
                return None
            return frame
        finally:
            self._lock.release()

    def wait_for_frame(self, stop: threading.Event, timeout: float) -> None:
        """Wake the IPC worker on publication. Time out only to check the peer."""
        with self._available:
            if self._latest is None and not stop.is_set():
                self._available.wait(timeout)

    def mark_sent(self) -> None:
        self._sent += 1

    def mark_send_error(self) -> None:
        self._send_errors += 1

    def mark_read_error(self) -> None:
        self._read_errors += 1

    def set_active(self, active: bool) -> None:
        """Update connection state and purge all queued data on either transition."""
        with self._lock:
            if self._active != active:
                self._latest = None
            self._active = active
            self._available.notify()

    def stats(self) -> UiSourceStats:
        if not self._lock.acquire(blocking=False):
            return UiSourceStats(self._offered, self._overwritten, self._rejected,
                                 self._stale, self._sent, self._send_errors,
                                 self._read_errors)
        try:
            return UiSourceStats(self._offered, self._overwritten, self._rejected,
                                 self._stale, self._sent, self._send_errors,
                                 self._read_errors)
        finally:
            self._lock.release()


class FrameSink(Protocol):
    def send_frame(self, frame: CapturedFrame) -> None: ...

    def close(self) -> None: ...

    def connection_alive(self) -> bool: ...


class UnixFrameSink:
    """AF_UNIX stream sink. Connect and send are for the worker thread only."""

    def __init__(self, path: str, *, timeout_seconds: float = 0.5,
                 sock: socket.socket | None = None) -> None:
        if not path and sock is None:
            raise ValueError("a local IPC socket path is required")
        if timeout_seconds <= 0:
            raise ValueError("socket timeout must be positive")
        if sock is not None and sock.family != socket.AF_UNIX:
            raise ValueError("UI IPC accepts only AF_UNIX sockets")
        self.path = path
        self.timeout_seconds = timeout_seconds
        self._socket = sock
        self._poller = None

    def connect(self) -> None:
        if self._socket is not None:
            return
        path_info = Path(self.path).lstat()
        parent_info = Path(self.path).parent.stat()
        identity = (path_info.st_dev, path_info.st_ino)
        if (not stat.S_ISSOCK(path_info.st_mode) or path_info.st_uid != os.getuid()
                or stat.S_IMODE(path_info.st_mode) != 0o600
                or not stat.S_ISDIR(parent_info.st_mode) or parent_info.st_uid != os.getuid()
                or parent_info.st_mode & 0o077):
            raise PermissionError("AF_UNIX receiver path is not private and owned by this user")
        connection = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        connection.settimeout(self.timeout_seconds)
        try:
            connection.connect(self.path)
            connected_info = Path(self.path).lstat()
            if (not stat.S_ISSOCK(connected_info.st_mode)
                    or (connected_info.st_dev, connected_info.st_ino) != identity):
                raise PermissionError("AF_UNIX receiver path changed during connection")
        except BaseException:
            connection.close()
            raise
        self._socket = connection

    def send_frame(self, frame: CapturedFrame) -> None:
        if frame.feed_id != "ui":
            raise ValueError("UI IPC sink only accepts the ui feed")
        if self._socket is None:
            self.connect()
        assert self._socket is not None
        # One worker owns this stream. A failed write closes it, so a partial
        # frame can never be spliced into the following record.
        self._socket.sendall(encode_ipc_header(frame))
        self._socket.sendall(frame.payload)

    def connection_alive(self) -> bool:
        connection = self._socket
        if connection is None:
            return False
        if self._poller is None:
            self._poller = select.poll()
            self._poller.register(connection, select.POLLIN | select.POLLPRI)
        ready = self._poller.poll(0)
        if not ready:
            return True
        if ready[0][1] & (select.POLLERR | select.POLLHUP | select.POLLNVAL | select.POLLPRI):
            return False
        try:
            data = connection.recv(1, socket.MSG_PEEK | socket.MSG_DONTWAIT)
        except (BlockingIOError, InterruptedError):
            return True
        except OSError:
            return False
        return bool(data)

    def close(self) -> None:
        connection, self._socket = self._socket, None
        self._poller = None
        if connection is not None:
            connection.close()


def _recv_exact(sock: socket.socket, size: int) -> bytes:
    first = sock.recv(size)
    if len(first) == size:
        return first
    if not first:
        raise EOFError("truncated UI IPC record")
    chunks = bytearray(size)
    remaining = memoryview(chunks)
    remaining[:len(first)] = first
    remaining = remaining[len(first):]
    del first
    while remaining:
        received = sock.recv_into(remaining)
        if not received:
            raise EOFError("truncated UI IPC record")
        remaining = remaining[received:]
    return bytes(chunks)


def receive_ui_frame(sock: socket.socket) -> CapturedFrame:
    """Read one typed record on a worker and reject non-UI or malformed data."""
    header = _recv_exact(sock, IPC_HEADER_SIZE)
    payload_size = int.from_bytes(header[-4:], "big")
    if payload_size < 1 or payload_size > MAX_IPC_PAYLOAD:
        raise ValueError("invalid UI IPC payload length")
    decoded = decode_ipc_message(header, payload=_recv_exact(sock, payload_size))
    if not isinstance(decoded, CapturedFrame) or decoded.feed_id != "ui":
        raise ValueError("UI IPC record must contain a ui captured frame")
    if len(decoded.payload) != decoded.width * decoded.height * _RGBA_CHANNELS:
        raise ValueError("UI IPC RGBA dimensions do not match payload length")
    return decoded


class UnixFrameReceiver:
    """Owned, private AF_UNIX receiver with a one-frame latest-value slot.

    The parent directory must already exist and be owned by this UID. The
    receiver refuses any pre-existing path, binds a mode-0600 socket, accepts
    one producer at a time, and removes only the socket inode it created.
    ``get_latest`` transfers ownership of the newest frame to its caller.
    """

    def __init__(self, path: str, *, socket_timeout: float = 0.25,
                 max_frame_age_ns: int = 500_000_000,
                 clock_ns: Callable[[], int] = time.monotonic_ns) -> None:
        if not path or len(os.fsencode(path)) >= 104:
            raise ValueError("AF_UNIX socket path is empty or too long")
        if socket_timeout <= 0 or max_frame_age_ns <= 0:
            raise ValueError("socket timeout and frame age limit must be positive")
        self.path = Path(path)
        self.socket_timeout = socket_timeout
        self.max_frame_age_ns = max_frame_age_ns
        self.clock_ns = clock_ns
        self._cancel: socket.socket | None = None
        self._peer: socket.socket | None = None
        self._thread: threading.Thread | None = None
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self._latest: CapturedFrame | None = None
        self._error: str | None = None
        self._created_identity: tuple[int, int] | None = None

    def start(self) -> None:
        if self._thread is not None and self._thread.is_alive():
            if self._stop.is_set():
                raise RuntimeError("previous UI receiver is still stopping")
            return
        parent = self.path.parent
        parent_info = parent.stat()
        if (not stat.S_ISDIR(parent_info.st_mode) or parent_info.st_uid != os.getuid()
                or parent_info.st_mode & 0o077):
            raise PermissionError("AF_UNIX socket directory must be private and owned by this user")
        try:
            self.path.lstat()
        except FileNotFoundError:
            pass
        else:
            raise FileExistsError("refusing to replace an existing AF_UNIX path")
        server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        server.setblocking(False)
        try:
            server.bind(str(self.path))
            info = self.path.lstat()
            self._created_identity = (info.st_dev, info.st_ino)
            os.chmod(self.path, 0o600, follow_symlinks=False)
            info = self.path.lstat()
            if (not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.getuid()
                    or stat.S_IMODE(info.st_mode) != 0o600):
                raise PermissionError("AF_UNIX socket ownership or mode validation failed")
            server.listen(1)
            wake, cancel = socket.socketpair()
        except BaseException:
            server.close()
            self._unlink_owned_path()
            raise
        self._cancel = cancel
        self._stop.clear()
        self._thread = threading.Thread(target=self._serve, args=(server, wake),
                                        name="comma-ui-ipc-receiver", daemon=True)
        try:
            self._thread.start()
        except BaseException:
            self._thread = self._cancel = None
            cancel.close()
            wake.close()
            server.close()
            self._unlink_owned_path()
            raise

    def _serve(self, server: socket.socket, wake: socket.socket) -> None:
        # Closing a listening socket in another thread need not wake accept().
        # Wait on a private cancellation endpoint as well, without idle polling.
        with server, wake:
            poller = select.poll()
            poller.register(server, select.POLLIN)
            poller.register(wake, select.POLLIN)
            while not self._stop.is_set():
                try:
                    if any(fd == wake.fileno() for fd, _ in poller.poll()):
                        return
                    connection, _ = server.accept()
                except BlockingIOError:
                    continue
                except OSError:
                    return
                with connection:
                    connection.settimeout(self.socket_timeout)
                    with self._lock:
                        if self._stop.is_set():
                            return
                        self._peer = connection
                    try:
                        while not self._stop.is_set():
                            frame = receive_ui_frame(connection)
                            with self._lock:
                                if self._stop.is_set():
                                    return
                                self._latest = frame
                                self._error = None
                    except (EOFError, OSError, ValueError) as exc:
                        with self._lock:
                            if not self._stop.is_set():
                                self._error = type(exc).__name__
                    finally:
                        with self._lock:
                            self._peer = None

    def get_latest(self) -> CapturedFrame | None:
        with self._lock:
            frame, self._latest = self._latest, None
        if frame is None or frame.clock_domain != ClockDomain.MONOTONIC_NS:
            return None
        age_ns = self.clock_ns() - frame.captured_at_ns
        if age_ns < 0 or age_ns > self.max_frame_age_ns:
            return None
        return frame

    @property
    def last_error(self) -> str | None:
        with self._lock:
            return self._error

    def close(self) -> None:
        self._stop.set()
        cancel, self._cancel = self._cancel, None
        if cancel is not None:
            cancel.close()
        with self._lock:
            self._latest = None
            if self._peer is not None:
                try:
                    self._peer.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass  # Peer already gone.
        thread = self._thread
        if thread is not None and thread is not threading.current_thread():
            thread.join(timeout=1.0)
            if not thread.is_alive():
                self._thread = None
        self._unlink_owned_path()

    def _unlink_owned_path(self) -> None:
        identity, self._created_identity = self._created_identity, None
        if identity is None:
            return
        try:
            info = self.path.lstat()
        except FileNotFoundError:
            return
        if (stat.S_ISSOCK(info.st_mode) and info.st_uid == os.getuid()
                and (info.st_dev, info.st_ino) == identity):
            self.path.unlink()


class UiFrameIpcWorker:
    """Reconnectable background sender; failed frames are dropped, never replayed stale."""

    def __init__(self, mailbox: _FrameMailbox, sink_factory: Callable[[], FrameSink], *,
                 retry_seconds: float = 0.1, idle_wait_seconds: float = _CAPTURE_PERIOD_NS / 1e9,
                 on_connection_state: Callable[[bool], None] | None = None) -> None:
        if retry_seconds <= 0 or idle_wait_seconds <= 0:
            raise ValueError("worker wait intervals must be positive")
        self.mailbox = mailbox
        self.sink_factory = sink_factory
        self.retry_seconds = retry_seconds
        self.idle_wait_seconds = idle_wait_seconds
        self.on_connection_state = on_connection_state or (lambda _active: None)

    def _connection_state(self, active: bool) -> None:
        self.on_connection_state(active)

    def run(self, stop: threading.Event) -> None:
        """Run only from a worker thread; all connect/write waits are off the UI thread."""
        sink: FrameSink | None = None
        try:
            while not stop.is_set():
                if sink is None:
                    try:
                        sink = self.sink_factory()
                        if stop.is_set():
                            break
                        self._connection_state(True)
                    except OSError:
                        stop.wait(self.retry_seconds)
                        continue
                frame = self.mailbox.take_latest()
                if frame is None:
                    alive = getattr(sink, "connection_alive", None)
                    if callable(alive) and not alive():
                        self._connection_state(False)
                        try:
                            sink.close()
                        finally:
                            sink = None
                        stop.wait(self.retry_seconds)
                        continue
                    self.mailbox.wait_for_frame(stop, self.idle_wait_seconds)
                    continue
                try:
                    sink.send_frame(frame)
                    self.mailbox.mark_sent()
                except (OSError, ValueError):
                    self.mailbox.mark_send_error()
                    self._connection_state(False)
                    try:
                        sink.close()
                    finally:
                        sink = None
                    stop.wait(self.retry_seconds)
        finally:
            self._connection_state(False)
            if sink is not None:
                sink.close()


class UiFrameSourceAdapter:
    """Public UI-side entry point: bounded offer for render code, worker for IPC."""

    def __init__(self, socket_path: str, *, max_age_ns: int = 500_000_000,
                 clock_ns: Callable[[], int] = time.monotonic_ns,
                 sink_factory: Callable[[], FrameSink] | None = None,
                 initially_active: bool = False) -> None:
        self._mailbox = _FrameMailbox(max_age_ns=max_age_ns, clock_ns=clock_ns)
        self._mailbox.set_active(initially_active)
        self._clock_ns = clock_ns
        self._capture_cadence = _CaptureCadence(clock_ns)
        self._active = initially_active
        factory = sink_factory or (lambda: _connected_unix_sink(socket_path))
        self._worker = UiFrameIpcWorker(self._mailbox, factory,
                                        on_connection_state=self._set_connection_state)
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def offer_screen(self, screen) -> bool:
        """Offer a pre-read screen only if connected and the 20 FPS slot is due."""
        if not self._active or not self._capture_cadence.claim():
            return False
        if not self._active:
            return False
        return self._mailbox.offer_screen(screen)

    @property
    def active(self) -> bool:
        """True only while the worker has an established receiver connection."""
        return self._active

    def capture_if_active(self, read_screen: Callable[[], object]) -> bool:
        """Renderer helper: avoid even reading the framebuffer while idle or rate-limited."""
        if not self._active or not self._capture_cadence.claim():
            return False
        if not self._active:
            return False
        try:
            screen = read_screen()
        except Exception:
            self._mailbox.mark_read_error()
            return False
        if not self._active:
            return False
        return self._mailbox.offer_screen(screen)

    def start(self) -> None:
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._worker.run, args=(self._stop,),
                                        name="zoompilot-ui-frame-ipc", daemon=True)
        self._thread.start()

    def close(self, timeout: float = 1.0) -> None:
        """Request worker shutdown without waiting on a socket operation."""
        self._stop.set()
        self._set_connection_state(False)
        # Retain the worker until it exits. A bounded join may return while
        # the socket is still blocked; start() must not clear its stop event.
        thread = self._thread
        if thread is not None and thread is not threading.current_thread():
            thread.join(timeout=max(0.0, timeout))

    def stats(self) -> UiSourceStats:
        return self._mailbox.stats()

    def _set_connection_state(self, active: bool) -> None:
        if active:
            self._mailbox.set_active(True)
            self._capture_cadence.reset()
            self._active = True
        else:
            self._active = False
            self._mailbox.set_active(False)
            self._capture_cadence.reset()


class _CaptureCadence:
    """Non-drifting 20 FPS gate that skips elapsed slots without sleeping."""

    PERIOD_NS = _CAPTURE_PERIOD_NS

    def __init__(self, clock_ns: Callable[[], int]) -> None:
        self._clock_ns = clock_ns
        self._lock = threading.Lock()
        self._next_slot_ns = 0

    def claim(self) -> bool:
        now = self._clock_ns()
        if not self._lock.acquire(blocking=False):
            return False
        try:
            if now < self._next_slot_ns:
                return False
            if self._next_slot_ns == 0:
                self._next_slot_ns = now + self.PERIOD_NS
            else:
                elapsed_slots = (now - self._next_slot_ns) // self.PERIOD_NS + 1
                self._next_slot_ns += elapsed_slots * self.PERIOD_NS
            return True
        finally:
            self._lock.release()

    def reset(self) -> None:
        with self._lock:
            self._next_slot_ns = 0


def _connected_unix_sink(path: str) -> UnixFrameSink:
    sink = UnixFrameSink(path)
    sink.connect()
    return sink
