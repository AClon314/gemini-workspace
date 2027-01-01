"""Offline deterministic tests for UI dump parsing, geometry math, and turn isolation."""

from __future__ import annotations

import pytest

from helpers.geometry import (
    Rect,
    action_bar_inline_slot,
    parse_bounds,
    streaming_canvas_region,
    vertical_center_delta,
)
from helpers.ui_dump import (
    GEMINI_PACKAGE,
    IDS,
    OVERLAY_PACKAGE_DEFAULT,
    filter_active_turn_calls,
    find_first_by_id,
    find_overlay_nodes,
    find_thread_items,
    is_streaming,
    parse_ui_dump,
    safe_viewport,
)

SAMPLE_ROBIN_DUMP = f"""<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node package="{GEMINI_PACKAGE}" class="android.widget.FrameLayout" resource-id="{IDS['chat_header']}" bounds="[0,0][1080,283]">
    <node package="{GEMINI_PACKAGE}" class="android.widget.TextView" text="Gemini" bounds="[140,155][360,234]" />
    <node package="{GEMINI_PACKAGE}" class="android.widget.ImageButton" content-desc="New chat" bounds="[840,150][940,240]" />
  </node>
  <node package="{GEMINI_PACKAGE}" class="androidx.recyclerview.widget.RecyclerView" resource-id="{IDS['chat_list']}" bounds="[0,0][1080,2376]">
    <node package="{GEMINI_PACKAGE}" class="android.view.ViewGroup" resource-id="{IDS['assistant_turn']}" bounds="[61,711][1019,884]" />
    <node package="{GEMINI_PACKAGE}" class="android.view.ViewGroup" resource-id="{IDS['actions_section']}" bounds="[61,1800][1019,1910]">
      <node package="{GEMINI_PACKAGE}" class="android.view.ViewGroup" resource-id="{IDS['actions_group']}" bounds="[61,1805][540,1905]" />
      <node package="{GEMINI_PACKAGE}" class="android.widget.ImageButton" resource-id="{IDS['tts_button']}" bounds="[915,1805][1019,1905]" />
    </node>
    <node package="{GEMINI_PACKAGE}" class="android.view.View" resource-id="{IDS['streaming_status']}" bounds="[0,0][1,1]" />
  </node>
  <node package="{GEMINI_PACKAGE}" class="android.view.ViewGroup" resource-id="{IDS['chat_footer']}" bounds="[0,2110][1080,2376]" />
  <node package="{GEMINI_PACKAGE}" class="android.view.ViewGroup" resource-id="{IDS['drawer_container']}" bounds="[0,0][860,2376]">
    <node package="{GEMINI_PACKAGE}" class="android.view.ViewGroup" resource-id="{GEMINI_PACKAGE}:id/thread_item_1" text="Gemini Workspace 使用情况查询" bounds="[40,320][820,440]" />
  </node>
  <node package="{OVERLAY_PACKAGE_DEFAULT}" class="android.widget.LinearLayout" text="3 cmd" bounds="[560,1820][890,1890]" />
</hierarchy>
"""


def test_parse_bounds_valid_and_invalid() -> None:
    rect = parse_bounds("[61,586][1019,1035]")
    assert rect == Rect(61, 586, 1019, 1035)
    assert rect.width == 958
    assert rect.height == 449
    with pytest.raises(ValueError):
        parse_bounds("not-a-bounds")


def test_safe_viewport_matches_pkg110_baseline() -> None:
    nodes = parse_ui_dump(SAMPLE_ROBIN_DUMP)
    vp = safe_viewport(nodes)
    assert vp == Rect(0, 283, 1080, 2110)
    assert is_streaming(nodes) is True
    assert len(find_thread_items(nodes)) == 1


def test_action_bar_inline_slot_has_no_overlap() -> None:
    nodes = parse_ui_dump(SAMPLE_ROBIN_DUMP)
    actions = find_first_by_id(nodes, IDS["actions_group"])
    tts = find_first_by_id(nodes, IDS["tts_button"])
    pill = find_overlay_nodes(nodes)[0]
    assert actions is not None and tts is not None

    slot = action_bar_inline_slot(actions.bounds, tts.bounds)
    assert slot == Rect(540, 1805, 915, 1905)
    assert pill.bounds.is_inside(slot)
    assert pill.bounds.overlap_area(actions.bounds) == 0
    assert pill.bounds.overlap_area(tts.bounds) == 0
    assert vertical_center_delta(pill.bounds, slot) <= 2.0


def test_header_dock_avoids_title_and_actions() -> None:
    header_dock = Rect(472, 158, 805, 231)
    title_rect = Rect(140, 155, 360, 234)
    new_chat_btn = Rect(840, 150, 940, 240)
    content_top = 283

    assert not header_dock.intersects(title_rect)
    assert not header_dock.intersects(new_chat_btn)
    assert header_dock.bottom <= content_top


def test_streaming_canvas_collapses_when_space_is_tight() -> None:
    turn = Rect(61, 711, 1019, 884)
    footer_normal = Rect(0, 2110, 1080, 2376)
    canvas = streaming_canvas_region(turn, footer_normal)
    assert canvas == Rect(61, 908, 1019, 2086)

    # Simulate IME keyboard pushed up close to turn bottom
    footer_ime = Rect(0, 1000, 1080, 2376)
    assert streaming_canvas_region(turn, footer_ime, min_height=120) is None


def test_single_turn_isolation_filters_reused_mcp_session_calls() -> None:
    calls = [
        {
            "id": 100,
            "session_id": "shared-sess-1",
            "status": "DONE",
            "binding": {"turn_hash": "turn_prev"},
        },
        {
            "id": 101,
            "session_id": "shared-sess-1",
            "status": "DONE",
            "binding": {"turn_hash": "turn_curr"},
        },
        {
            "id": 102,
            "session_id": "shared-sess-2",
            "status": "RUNNING",
            "binding": None,
        },
        {
            "id": 103,
            "session_id": "shared-sess-1",
            "status": "DONE",
            "binding": None,
        },
    ]
    isolated = filter_active_turn_calls(
        calls=calls,
        active_turn_hash="turn_curr",
        streaming_baseline_call_id=102,
    )
    assert [c["id"] for c in isolated] == [101, 102, 103]


def test_viewport_clipping_and_snap_tolerance() -> None:
    vp = Rect(0, 283, 1080, 2110)
    partially_scrolled = Rect(608, 250, 1019, 342)
    clipped = partially_scrolled.clip_to(vp)
    assert clipped == Rect(608, 283, 1019, 342)
    assert clipped.is_inside(vp)

    target = Rect(560, 1820, 890, 1890)
    snapped = Rect(562, 1821, 891, 1890)
    assert target.distance_to(snapped) <= 4
