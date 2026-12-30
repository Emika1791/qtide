"""qtide_amazon_media_full_template.py
โครงไฟล์เต็มสำหรับเชื่อม BitChord quality เข้ากับ Amazon Music bridge ใน Qtide
"""

from __future__ import annotations

from qtide_quality_bridge import resolve_amazon_quality

VALID_AMAZON_TIERS = ("SPATIAL_ATMOS", "SPATIAL_RA360", "UHD", "HD", "SD", "LD")


def parse_quality(raw_quality: str | None, fallback: str = "HD") -> str:
    """รับค่า quality จาก BitChord หรือ Qtide แล้วแปลงเป็น tier ของ Amazon Music"""
    tier = resolve_amazon_quality(raw_quality, fallback=fallback)
    return tier if tier in VALID_AMAZON_TIERS else fallback


def prepare_track(track_id: str, requested_quality: str | None = None, fallback: str = "HD") -> dict:
    """เตรียมพารามิเตอร์ก่อนเรียก backend จริงของ qtide_amazon_media.py"""
    tier = parse_quality(requested_quality, fallback=fallback)
    return {
        "track_id": track_id,
        "quality_tier": tier,
    }
