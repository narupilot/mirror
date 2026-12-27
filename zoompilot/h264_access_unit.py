"""Shared H.264 Annex-B bounds and access-unit parsing.

This module is used by the native sender and H.264 profile checks. It has no
encoder, subprocess, or device dependency.
"""

from __future__ import annotations

from comma.media_contract import MAX_IPC_PAYLOAD


MAX_WIDTH = 3840
MAX_HEIGHT = 2160
MAX_RAW_BYTES = MAX_IPC_PAYLOAD
MAX_AU_BYTES = 1024 * 1024
MAX_CONFIG_BYTES = 64 * 1024
MAX_ANNEX_B_BYTES = MAX_AU_BYTES + MAX_CONFIG_BYTES


class H264StreamError(RuntimeError):
    """Shared bounded H.264 source or encoder failure."""


class AnnexBError(H264StreamError):
    """Malformed or over-sized Annex-B byte sequence."""


def _nal_ranges(data: bytes, max_bytes: int):
    """Yield validated NAL body bounds without copying a picture into Python."""
    if not isinstance(data, bytes) or not data or len(data) > min(max_bytes, MAX_IPC_PAYLOAD):
        raise AnnexBError("encoder output is outside the Annex-B byte bound")
    # Both Annex-B prefixes end in 00 00 01. Extra leading/trailing zero
    # bytes are padding. Search in C rather than slicing at each byte offset.
    marker = b"\x00\x00\x01"
    prefix = data.find(marker)
    if prefix < 0 or data.count(0, 0, prefix) != prefix:
        raise AnnexBError("encoder output is not Annex-B H.264")
    while prefix >= 0:
        start = prefix + 3
        prefix = data.find(marker, start)
        end = prefix if prefix >= 0 else len(data)
        if (start == end or data[start] & 0x80
                or (not data[start] and data.count(0, start, end) == end - start)):
            raise AnnexBError("encoder output contains an invalid NAL unit")
        yield data[start] & 0x1F, start, end


def annex_b_types(data: bytes, *, max_bytes: int = MAX_ANNEX_B_BYTES) -> set[int]:
    """Validate the entire access unit even after finding a picture NAL."""
    return {kind for kind, _, _ in _nal_ranges(data, max_bytes)}


def parse_annex_b_units(data: bytes) -> list[tuple[int, bytes]]:
    """Parse bounded Annex-B NALs and return canonical four-byte prefixes."""
    units = []
    for kind, start, end in _nal_ranges(data, MAX_ANNEX_B_BYTES):
        if start >= 4 and data[start - 4] == 0:
            nal = data[start - 4:end]
        else:
            nal = b"\x00" + data[start - 3:end]
        units.append((kind, nal.rstrip(b"\x00")))
    return units
