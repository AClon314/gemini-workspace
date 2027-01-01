"""Live ADB + Backend E2E test suite for Gemini Pi Overlay (v0.3.0+).

Run live device tests with:
  PI_OVERLAY_ADB_SERIAL=172.22.2.3:33363 pytest -m device
"""

from __future__ import annotations

import time
import pytest

from helpers.adb import AdbClient
from helpers.api import WorkspaceApiClient
from helpers.geometry import action_bar_inline_slot, vertical_center_delta
from helpers.ui_dump import (
    GEMINI_PACKAGE,
    IDS,
    filter_active_turn_calls,
    find_by_id,
    find_first_by_id,
    find_overlay_nodes,
    find_thread_items,
    is_streaming,
    parse_ui_dump,
    safe_viewport,
)


def _dump_nodes(adb: AdbClient):
    return parse_ui_dump(adb.dump_ui_xml())


@pytest.mark.device
def test_tc01_accessibility_mounted_and_package_gate(adb: AdbClient, overlay_package: str) -> None:
    """TC-01: Overlay accessibility service is enabled and hidden outside Robin chat."""
    acc_dump = adb.dumpsys_accessibility()
    assert overlay_package in acc_dump, f"{overlay_package} not enabled in AccessibilityService"

    adb.shell("am", "start", "-a", "android.settings.SETTINGS")
    time.sleep(1.2)
    settings_nodes = _dump_nodes(adb)
    assert not find_overlay_nodes(settings_nodes, overlay_package), (
        "Overlay should be hidden outside Gemini Robin chat"
    )

    adb.launch_package(GEMINI_PACKAGE)
    time.sleep(1.8)
    robin_nodes = _dump_nodes(adb)
    assert find_first_by_id(robin_nodes, IDS["chat_list"]) is not None, (
        "Expected Gemini chat list (assistant_robin_chat_history_list) in foreground"
    )


@pytest.mark.device
def test_tc02_action_bar_inline_and_no_close_button(adb: AdbClient, overlay_package: str) -> None:
    """TC-02: Completed reply embeds pill between ⋯ and 🔊 with no close (✕) button."""
    nodes = _dump_nodes(adb)
    actions_list = find_by_id(nodes, IDS["actions_group"])
    tts_list = find_by_id(nodes, IDS["tts_button"])
    if not actions_list or not tts_list:
        pytest.skip("Scroll a completed assistant reply into view before running TC-02")

    overlay_nodes = find_overlay_nodes(nodes, overlay_package)
    assert overlay_nodes, "Overlay pill not visible on completed Gemini turn"

    for node in overlay_nodes:
        assert node.text.strip() not in {"✕", "×", "X"}, f"Unexpected close button found: {node}"

    actions_rect = actions_list[-1].bounds
    tts_rect = tts_list[-1].bounds
    slot = action_bar_inline_slot(actions_rect, tts_rect)
    pill = overlay_nodes[0]

    assert pill.bounds.overlap_area(actions_rect) == 0, "Pill overlaps left action icons"
    assert pill.bounds.overlap_area(tts_rect) == 0, "Pill overlaps TTS button"
    assert pill.bounds.is_inside(slot, tolerance=6), f"Pill {pill.bounds} escaped slot {slot}"
    assert vertical_center_delta(pill.bounds, slot) <= 8.0


@pytest.mark.device
def test_tc03_header_dock_zero_occlusion(adb: AdbClient, overlay_package: str) -> None:
    """TC-03: Scrolling action bar off-screen docks pill inside chat header whitespace."""
    adb.swipe(540, 1500, 540, 500, 350)
    time.sleep(1.0)
    nodes = _dump_nodes(adb)
    header = find_first_by_id(nodes, IDS["chat_header"])
    overlay_nodes = find_overlay_nodes(nodes, overlay_package)
    if not header or not overlay_nodes:
        pytest.skip("Header or overlay not visible after scroll")

    pill = overlay_nodes[0]
    assert pill.bounds.bottom <= header.bounds.bottom + 4, (
        f"Header-docked pill {pill.bounds} overlaps message body below y={header.bounds.bottom}"
    )


@pytest.mark.device
@pytest.mark.api
@pytest.mark.interactive
def test_tc04_streaming_single_turn_isolation(
    adb: AdbClient,
    api_client: WorkspaceApiClient,
) -> None:
    """TC-04: During streaming, only current turn calls (turnHash / >baseline / RUNNING) show."""
    nodes = _dump_nodes(adb)
    if not is_streaming(nodes):
        pytest.skip("Trigger a live tool-calling response in Gemini before running TC-04")

    payload = api_client.get_calls()
    calls = payload.get("calls", [])
    baseline = max((c["id"] for c in calls if isinstance(c.get("id"), int)), default=0)
    active_turn = next(
        ((c.get("binding") or {}).get("turn_hash") for c in calls if c.get("status") == "RUNNING"),
        None,
    )
    isolated = filter_active_turn_calls(calls, active_turn, baseline)
    for call in isolated:
        binding = call.get("binding") or {}
        assert (
            call.get("status") == "RUNNING"
            or (isinstance(call.get("id"), int) and call["id"] > baseline)
            or (active_turn and binding.get("turn_hash") == active_turn)
        )


@pytest.mark.device
def test_tc05_ime_keyboard_safe_viewport(adb: AdbClient, overlay_package: str) -> None:
    """TC-05: Opening IME shifts footer up and overlay stays inside safe viewport."""
    before_nodes = _dump_nodes(adb)
    before_vp = safe_viewport(before_nodes)
    footer = find_first_by_id(before_nodes, IDS["chat_footer"])
    if not before_vp or not footer:
        pytest.skip("Chat header/footer not found")

    adb.tap(int(footer.bounds.center_x), int(footer.bounds.center_y))
    time.sleep(1.0)
    after_nodes = _dump_nodes(adb)
    after_vp = safe_viewport(after_nodes)
    assert after_vp is not None, "Safe viewport missing after IME opened"
    assert after_vp.bottom <= before_vp.bottom, "Footer did not remain at/above pre-IME position"

    for ov in find_overlay_nodes(after_nodes, overlay_package):
        assert ov.bounds.bottom <= after_vp.bottom + 4, "Overlay overlaps IME composer footer"


@pytest.mark.api
def test_tc06_backend_bindings_contract(api_client: WorkspaceApiClient) -> None:
    """TC-06: GET /web/api/calls returns threads aggregation and binding fields."""
    data = api_client.get_calls()
    assert "calls" in data, "Missing 'calls' field in /web/api/calls response"
    assert "threads" in data, "Missing 'threads' aggregation field in /web/api/calls response"

    for call in data["calls"][:10]:
        assert "id" in call
        assert "binding" in call


@pytest.mark.device
def test_tc07_left_drawer_thread_switch(adb: AdbClient, overlay_package: str) -> None:
    """TC-07: Swiping open left drawer reveals thread items and overlay thread entry."""
    adb.swipe(10, 1200, 860, 1200, 320)
    time.sleep(1.0)
    nodes = _dump_nodes(adb)
    drawer = find_first_by_id(nodes, IDS["drawer_container"])
    assert drawer is not None, "Left drawer container did not open"

    items = find_thread_items(nodes)
    assert items, "No thread_item nodes found inside left drawer"

    overlay_texts = " ".join(n.text for n in find_overlay_nodes(nodes, overlay_package))
    assert "会话 Trace" in overlay_texts or len(find_overlay_nodes(nodes, overlay_package)) > 0


@pytest.mark.device
def test_tc09_recovery_after_gemini_force_stop(adb: AdbClient, overlay_package: str) -> None:
    """TC-09: Restarting Gemini app re-attaches overlay without toggling accessibility."""
    adb.force_stop(GEMINI_PACKAGE)
    time.sleep(0.8)
    adb.launch_package(GEMINI_PACKAGE)
    time.sleep(2.2)

    nodes = _dump_nodes(adb)
    assert find_first_by_id(nodes, IDS["chat_list"]) is not None
    assert find_overlay_nodes(nodes, overlay_package), (
        "Overlay failed to recover from rootInActiveWindow after Gemini restart"
    )


@pytest.mark.device
def test_ec02_dark_light_mode_toggle_stability(adb: AdbClient, overlay_package: str) -> None:
    """EC-02: Toggling night mode keeps overlay mounted with valid non-zero bounds."""
    try:
        adb.set_night_mode(True)
        time.sleep(1.0)
        dark_nodes = find_overlay_nodes(_dump_nodes(adb), overlay_package)
        assert dark_nodes and dark_nodes[0].bounds.is_valid

        adb.set_night_mode(False)
        time.sleep(1.0)
        light_nodes = find_overlay_nodes(_dump_nodes(adb), overlay_package)
        assert light_nodes and light_nodes[0].bounds.is_valid
    finally:
        adb.set_night_mode(False)
