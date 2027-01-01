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
    GEMINI_LAUNCHER_PACKAGE,
    GEMINI_PACKAGE,
    IDS,
    filter_active_turn_calls,
    find_by_id,
    find_drawer_open_button,
    find_first_by_id,
    find_overlay_nodes,
    find_thread_items,
    is_streaming,
    parse_overlay_window,
    parse_ui_dump,
    safe_viewport,
)


def _dump_nodes(adb: AdbClient):
    return parse_ui_dump(adb.dump_ui_xml())


def _overlay_win(adb: AdbClient, overlay_package: str):
    return parse_overlay_window(adb.dumpsys_window(), overlay_package)


def _wait_for_overlay_window(adb: AdbClient, overlay_package: str, timeout_s: float = 5.0):
    deadline = time.monotonic() + timeout_s
    last = None
    while time.monotonic() < deadline:
        last = _overlay_win(adb, overlay_package)
        if last is not None and last.is_showing:
            return last
        time.sleep(0.4)
    return last


def _ensure_in_chat_thread(adb: AdbClient, retries: int = 2) -> list:
    """Guarantee foreground is inside an active Gemini Robin conversation thread."""
    nodes = _dump_nodes(adb)
    if find_first_by_id(nodes, IDS["chat_list"]) is not None:
        return nodes

    adb.launch_package(GEMINI_LAUNCHER_PACKAGE)
    time.sleep(1.8)
    nodes = _dump_nodes(adb)
    if find_first_by_id(nodes, IDS["chat_list"]) is not None:
        return nodes

    for _ in range(retries):
        menu_btn = find_drawer_open_button(nodes)
        if menu_btn is not None:
            adb.tap(int(menu_btn.bounds.center_x), int(menu_btn.bounds.center_y))
        else:
            adb.swipe(10, 1200, 860, 1200, 320)
        time.sleep(1.0)
        drawer_nodes = _dump_nodes(adb)
        items = find_thread_items(drawer_nodes)
        if items:
            first = items[0]
            adb.tap(int(first.bounds.center_x), int(first.bounds.center_y))
            time.sleep(1.8)
            nodes = _dump_nodes(adb)
            if find_first_by_id(nodes, IDS["chat_list"]) is not None:
                return nodes
    return nodes


@pytest.mark.device
def test_tc01_accessibility_mounted_and_package_gate(adb: AdbClient, overlay_package: str) -> None:
    """TC-01: Accessibility overlay is enabled, hidden in Settings, and visible in a chat thread."""
    acc_dump = adb.dumpsys_accessibility()
    assert overlay_package in acc_dump, f"{overlay_package} not enabled in AccessibilityService"

    adb.shell("am", "start", "-a", "android.settings.SETTINGS")
    time.sleep(1.2)
    win_settings = _overlay_win(adb, overlay_package)
    assert win_settings is None or not win_settings.is_showing, (
        f"Overlay should be hidden outside Gemini Robin chat, got {win_settings}"
    )

    robin_nodes = _ensure_in_chat_thread(adb)
    assert find_first_by_id(robin_nodes, IDS["chat_list"]) is not None, (
        "Expected Gemini chat list (assistant_robin_chat_history_list) in foreground"
    )
    win_robin = _wait_for_overlay_window(adb, overlay_package, timeout_s=5.0)
    assert win_robin is not None and win_robin.is_showing, (
        f"Expected visible ACCESSIBILITY_OVERLAY window in chat thread, got {win_robin}"
    )
    assert win_robin.cutout_mode == "shortEdges", f"Unexpected cutout mode: {win_robin.cutout_mode}"


@pytest.mark.device
def test_tc02_action_bar_inline_and_no_close_button(adb: AdbClient, overlay_package: str) -> None:
    """TC-02: Completed reply embeds pill between ⋯ and 🔊 with no close (✕) button."""
    nodes = _ensure_in_chat_thread(adb)
    actions_list = find_by_id(nodes, IDS["actions_group"])
    tts_list = find_by_id(nodes, IDS["tts_button"])
    if not actions_list or not tts_list:
        pytest.skip("Scroll a completed assistant reply into view before running TC-02")

    overlay_win = _overlay_win(adb, overlay_package)
    assert overlay_win is not None and overlay_win.is_showing and overlay_win.frame is not None

    for node in find_overlay_nodes(nodes, overlay_package):
        assert node.text.strip() not in {"✕", "×", "X"}, f"Unexpected close button found: {node}"

    actions_rect = actions_list[-1].bounds
    tts_rect = tts_list[-1].bounds
    slot = action_bar_inline_slot(actions_rect, tts_rect)
    pill = overlay_win.frame

    assert pill.overlap_area(actions_rect) == 0, "Pill overlaps left action icons"
    assert pill.overlap_area(tts_rect) == 0, "Pill overlaps TTS button"
    assert pill.is_inside(slot, tolerance=6), f"Pill {pill} escaped slot {slot}"
    assert vertical_center_delta(pill, slot) <= 8.0


@pytest.mark.device
def test_tc03_header_dock_zero_occlusion(adb: AdbClient, overlay_package: str) -> None:
    """TC-03: Scrolling action bar off-screen docks pill inside chat header whitespace."""
    _ensure_in_chat_thread(adb)
    adb.swipe(540, 1500, 540, 500, 350)
    time.sleep(1.0)
    nodes = _dump_nodes(adb)
    header = find_first_by_id(nodes, IDS["chat_header"])
    overlay_win = _overlay_win(adb, overlay_package)
    if not header or not overlay_win or not overlay_win.is_showing or not overlay_win.frame:
        pytest.skip("Header or overlay window not visible after scroll")

    assert overlay_win.frame.bottom <= header.bounds.bottom + 4, (
        f"Header-docked pill {overlay_win.frame} overlaps body below y={header.bounds.bottom}"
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
    before_nodes = _ensure_in_chat_thread(adb)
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

    overlay_win = _overlay_win(adb, overlay_package)
    if overlay_win and overlay_win.is_showing and overlay_win.frame:
        assert overlay_win.frame.bottom <= after_vp.bottom + 4, (
            f"Overlay {overlay_win.frame} overlaps IME composer footer {after_vp.bottom}"
        )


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
    """TC-07: Opening left drawer reveals thread items."""
    nodes = _ensure_in_chat_thread(adb)
    menu_btn = find_drawer_open_button(nodes)
    if menu_btn is not None:
        adb.tap(int(menu_btn.bounds.center_x), int(menu_btn.bounds.center_y))
    else:
        adb.swipe(10, 1200, 860, 1200, 320)
    time.sleep(1.0)

    drawer_nodes = _dump_nodes(adb)
    drawer = find_first_by_id(drawer_nodes, IDS["drawer_container"])
    assert drawer is not None, "Left drawer container did not open"

    items = find_thread_items(drawer_nodes)
    assert items, "No thread_item nodes found inside left drawer"

    # Close drawer by selecting the first thread so subsequent tests stay inside chat
    adb.tap(int(items[0].bounds.center_x), int(items[0].bounds.center_y))
    time.sleep(1.2)


@pytest.mark.device
def test_tc09_recovery_after_gemini_force_stop(adb: AdbClient, overlay_package: str) -> None:
    """TC-09: Restarting Gemini app re-attaches overlay without toggling accessibility."""
    adb.force_stop(GEMINI_PACKAGE)
    time.sleep(0.8)
    robin_nodes = _ensure_in_chat_thread(adb)
    assert find_first_by_id(robin_nodes, IDS["chat_list"]) is not None

    overlay_win = _wait_for_overlay_window(adb, overlay_package, timeout_s=5.0)
    assert overlay_win is not None and overlay_win.is_showing, (
        f"Overlay failed to recover after Gemini restart: {overlay_win}"
    )


@pytest.mark.device
def test_ec02_dark_light_mode_toggle_stability(adb: AdbClient, overlay_package: str) -> None:
    """EC-02: Toggling night mode keeps overlay mounted with valid non-zero frame."""
    _ensure_in_chat_thread(adb)
    try:
        adb.set_night_mode(True)
        time.sleep(1.2)
        dark_win = _wait_for_overlay_window(adb, overlay_package, timeout_s=4.0)
        assert dark_win is not None and dark_win.is_showing, f"Dark mode overlay missing: {dark_win}"

        adb.set_night_mode(False)
        time.sleep(1.2)
        light_win = _wait_for_overlay_window(adb, overlay_package, timeout_s=4.0)
        assert light_win is not None and light_win.is_showing, f"Light mode overlay missing: {light_win}"
    finally:
        adb.set_night_mode(False)


def _wait_streaming_state(adb: AdbClient, expected: bool, timeout_s: float = 20.0) -> list:
    deadline = time.monotonic() + timeout_s
    nodes = _dump_nodes(adb)
    while time.monotonic() < deadline:
        nodes = _dump_nodes(adb)
        if is_streaming(nodes) == expected:
            return nodes
        time.sleep(0.5)
    return nodes


def _send_prompt(adb: AdbClient, prompt_text: str) -> None:
    nodes = _dump_nodes(adb)
    footer = find_first_by_id(nodes, IDS["chat_footer"])
    assert footer is not None, "Composer footer not visible for prompt input"
    adb.tap(int(footer.bounds.center_x), int(footer.bounds.center_y))
    time.sleep(0.5)
    safe_text = prompt_text.replace(" ", "%s")
    adb.shell("input", "text", safe_text)
    time.sleep(0.3)
    adb.shell("input", "keyevent", "66")  # KEYCODE_ENTER


@pytest.mark.device
@pytest.mark.api
@pytest.mark.interactive
def test_tc10_full_two_turn_new_thread_lifecycle(
    adb: AdbClient,
    api_client: WorkspaceApiClient,
    overlay_package: str,
) -> None:
    """TC-10: Pre-check -> New chat -> Turn 1 streaming/done -> Turn 2 in same thread."""
    # Phase 0: Pre-state baseline
    pre_calls = api_client.get_calls().get("calls", [])
    baseline_0 = max((c["id"] for c in pre_calls if isinstance(c.get("id"), int)), default=0)

    # Phase 1: Start a NEW conversation and assert clean isolation
    adb.launch_package(GEMINI_LAUNCHER_PACKAGE)
    time.sleep(1.5)
    pre_win = _overlay_win(adb, overlay_package)
    if pre_win is not None and pre_win.is_showing:
        assert pre_win.frame is not None and pre_win.frame.is_valid

    # Phase 2: Send Turn 1 and assert streaming state isolates from baseline_0
    _send_prompt(adb, "e2e_turn1_ping")
    streaming_nodes_1 = _wait_streaming_state(adb, expected=True, timeout_s=15.0)
    assert is_streaming(streaming_nodes_1), "Expected Turn 1 to enter streaming state"
    t1_live_calls = filter_active_turn_calls(
        api_client.get_calls().get("calls", []),
        active_turn_hash=None,
        streaming_baseline_call_id=baseline_0,
    )
    assert all(
        c["id"] > baseline_0 or c.get("status") == "RUNNING" for c in t1_live_calls
    ), "Turn 1 live calls leaked pre-existing history"

    # Phase 3: Wait for Turn 1 completion and assert streaming ended cleanly
    done_nodes_1 = _wait_streaming_state(adb, expected=False, timeout_s=45.0)
    assert not is_streaming(done_nodes_1), "Turn 1 did not finish streaming within timeout"
    after_t1_calls = api_client.get_calls().get("calls", [])
    baseline_1 = max((c["id"] for c in after_t1_calls if isinstance(c.get("id"), int)), default=baseline_0)

    # Phase 4: Send Turn 2 in the SAME conversation and assert Turn 2 isolation
    _send_prompt(adb, "e2e_turn2_followup")
    streaming_nodes_2 = _wait_streaming_state(adb, expected=True, timeout_s=15.0)
    assert is_streaming(streaming_nodes_2), "Expected Turn 2 to enter streaming state"
    t2_live_calls = filter_active_turn_calls(
        api_client.get_calls().get("calls", []),
        active_turn_hash=None,
        streaming_baseline_call_id=baseline_1,
    )
    assert all(
        c["id"] > baseline_1 or c.get("status") == "RUNNING" for c in t2_live_calls
    ), "Turn 2 live calls leaked Turn 1 calls"

    # Phase 5: Wait for Turn 2 completion
    done_nodes_2 = _wait_streaming_state(adb, expected=False, timeout_s=45.0)
    assert not is_streaming(done_nodes_2), "Turn 2 did not finish streaming within timeout"
