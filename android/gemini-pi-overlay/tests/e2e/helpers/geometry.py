"""Geometry utilities for Android bounds parsing and overlay overlap assertions."""

from __future__ import annotations

from dataclasses import dataclass
import re

_BOUNDS_RE = re.compile(r"^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$")


@dataclass(frozen=True)
class Rect:
    left: int
    top: int
    right: int
    bottom: int

    @property
    def width(self) -> int:
        return max(0, self.right - self.left)

    @property
    def height(self) -> int:
        return max(0, self.bottom - self.top)

    @property
    def center_x(self) -> float:
        return (self.left + self.right) / 2.0

    @property
    def center_y(self) -> float:
        return (self.top + self.bottom) / 2.0

    @property
    def is_valid(self) -> bool:
        return self.right > self.left and self.bottom > self.top

    def intersects(self, other: "Rect") -> bool:
        return not (
            self.right <= other.left
            or self.left >= other.right
            or self.bottom <= other.top
            or self.top >= other.bottom
        )

    def overlap_area(self, other: "Rect") -> int:
        if not self.intersects(other):
            return 0
        dx = min(self.right, other.right) - max(self.left, other.left)
        dy = min(self.bottom, other.bottom) - max(self.top, other.top)
        return max(0, dx) * max(0, dy)

    def is_inside(self, container: "Rect", tolerance: int = 0) -> bool:
        return (
            self.left >= container.left - tolerance
            and self.top >= container.top - tolerance
            and self.right <= container.right + tolerance
            and self.bottom <= container.bottom + tolerance
        )

    def clip_to(self, viewport: "Rect") -> "Rect":
        return Rect(
            left=max(self.left, viewport.left),
            top=max(self.top, viewport.top),
            right=min(self.right, viewport.right),
            bottom=min(self.bottom, viewport.bottom),
        )

    def distance_to(self, other: "Rect") -> int:
        return max(
            abs(self.left - other.left),
            abs(self.top - other.top),
            abs(self.right - other.right),
            abs(self.bottom - other.bottom),
        )


def parse_bounds(raw: str) -> Rect:
    """Parse Android UIAutomator bounds string '[l,t][r,b]' into a Rect."""
    match = _BOUNDS_RE.match(raw.strip())
    if not match:
        raise ValueError(f"Invalid Android bounds string: {raw!r}")
    left, top, right, bottom = (int(group) for group in match.groups())
    return Rect(left=left, top=top, right=right, bottom=bottom)


def action_bar_inline_slot(actions_rect: Rect, tts_rect: Rect) -> Rect:
    """Compute the empty slot between action icons (⋯) and TTS button (🔊)."""
    return Rect(
        left=actions_rect.right,
        top=min(actions_rect.top, tts_rect.top),
        right=tts_rect.left,
        bottom=max(actions_rect.bottom, tts_rect.bottom),
    )


def streaming_canvas_region(
    turn_rect: Rect,
    footer_rect: Rect,
    margin_x: int = 61,
    gap_y: int = 24,
    screen_width: int = 1080,
    min_height: int = 120,
) -> Rect | None:
    """Compute the expected STREAMING_CANVAS region below an assistant turn.

    Returns None when remaining whitespace is smaller than min_height,
    indicating the overlay should collapse to a compact pill.
    """
    top = turn_rect.bottom + gap_y
    bottom = footer_rect.top - gap_y
    if bottom - top < min_height:
        return None
    return Rect(left=margin_x, top=top, right=screen_width - margin_x, bottom=bottom)


def vertical_center_delta(a: Rect, b: Rect) -> float:
    return abs(a.center_y - b.center_y)
