"""qtide_apple_full_template.py
โครงไฟล์เต็มสำหรับเชื่อม BitChord quality เข้ากับ Apple Music bridge ใน Qtide
"""

from __future__ import annotations

from qtide_quality_bridge import resolve_apple_quality

_QUALITIES = ("hires", "lossless", "high")


def parse_quality(raw_quality: str | None, fallback: str = "lossless") -> str:
    """รับค่า quality จาก BitChord หรือ Qtide แล้วแปลงเป็น key ของ Apple Music"""
    key = resolve_apple_quality(raw_quality, fallback=fallback)
    return key if key in _QUALITIES else fallback


def prepare_track(track_id: str, requested_quality: str | None = None, fallback: str = "lossless") -> dict:
    """เตรียมพารามิเตอร์ก่อนเรียก backend จริงของ qtide_apple.py"""
    quality = parse_quality(requested_quality, fallback=fallback)
    return {
        "track_id": track_id,
        "quality": quality,
    }
