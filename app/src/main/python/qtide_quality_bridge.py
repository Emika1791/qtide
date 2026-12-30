"""Helper module for normalizing BitChord quality requests inside Qtide Python bridges."""

from __future__ import annotations

AMAZON_QUALITY_MAP = {
    "spatial_atmos": "SPATIAL_ATMOS",
    "atmos": "SPATIAL_ATMOS",
    "dolby_atmos": "SPATIAL_ATMOS",
    "spatial_ra360": "SPATIAL_RA360",
    "ra360": "SPATIAL_RA360",
    "hires": "HD",
    "hi_res": "HD",
    "hi_res_lossless": "HD",
    "uhd": "HD",
    "max": "HD",
    "lossless": "HD",
    "cd": "HD",
    "flac": "HD",
    "hd": "HD",
    "high": "SD",
    "sd": "SD",
    "low": "LD",
    "ld": "LD",
}

APPLE_QUALITY_MAP = {
    "spatial_atmos": "hires",
    "atmos": "hires",
    "dolby_atmos": "hires",
    "spatial_ra360": "hires",
    "ra360": "hires",
    "hires": "hires",
    "hi_res": "hires",
    "hi_res_lossless": "hires",
    "uhd": "hires",
    "max": "hires",
    "lossless": "lossless",
    "cd": "lossless",
    "flac": "lossless",
    "hd": "lossless",
    "high": "high",
    "sd": "high",
    "low": "high",
    "ld": "high",
}


def normalize_quality_key(raw: str | None, fallback: str = "lossless") -> str:
    if raw is None:
        return fallback
    cleaned = raw.strip().lower().replace("-", "_").replace(" ", "_")
    if not cleaned or cleaned in ("auto", "default"):
        return fallback
    return cleaned


def resolve_amazon_quality(raw: str | None, fallback: str = "HD") -> str:
    key = normalize_quality_key(raw, fallback=fallback.lower())
    return AMAZON_QUALITY_MAP.get(key, fallback.upper())


def resolve_apple_quality(raw: str | None, fallback: str = "lossless") -> str:
    key = normalize_quality_key(raw, fallback=fallback.lower())
    return APPLE_QUALITY_MAP.get(key, fallback.lower())
