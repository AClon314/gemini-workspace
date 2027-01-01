"""UIAutomator XML parsing and Gemini Robin node selectors."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Iterable
import xml.etree.ElementTree as ET

from helpers.geometry import Rect, parse_bounds

GEMINI_PACKAGE = "com.google.android.googlequicksearchbox"
OVERLAY_PACKAGE_DEFAULT = "com.geminiworkspace.pioverlay"

# Verified Gemini Robin resource IDs (requires flagIncludeNotImportantViews in AccessibilityService)
IDS = {
    "chat_list": f"{GEMINI_PACKAGE}:id/assistant_robin_chat_history_list",
    "chat_header": f"{GEMINI_PACKAGE}:id/assistant_robin_chat_header_container",
    "chat_footer": f"{GEMINI_PACKAGE}:id/assistant_chat_history_footer",
    "actions_section": f"{GEMINI_PACKAGE}:id/assistant_robin_message_content_actions_section",
    "actions_group": f"{GEMINI_PACKAGE}:id/assistant_robin_message_content_actions",
    "tts_button": f"{GEMINI_PACKAGE}:id/assistant_robin_action_menu_tts_button",
    "agent_processing": f"{GEMINI_PACKAGE}:id/assistant_robin_agent_processing_view",
    "assistant_turn": f"{GEMINI_PACKAGE}:id/assistant_robin_content_message_container",
    "streaming_status": f"{GEMINI_PACKAGE}:id/assistant_robin_response_streaming_status_a11y",
    "drawer_container": f"{GEMINI_PACKAGE}:id/assistant_robin_side_nav_host_drawer_container",
    "user_message": f"{GEMINI_PACKAGE}:id/assistant_robin_user_message_text",
}


@dataclass(frozen=True)
class UiNode:
    resource_id: str
    class_name: str
    package: str
    text: str
    content_desc: str
    bounds: Rect
    clickable: bool = False
    visible_to_user: bool = True

    def matches_id(self, full_id: str) -> bool:
        return self.resource_id == full_id


def parse_ui_dump(xml_text: str) -> list[UiNode]:
    """Parse raw `uiautomator dump` XML into UiNode objects."""
    start = xml_text.find("<?xml")
    if start == -1:
        start = xml_text.find("<hierarchy")
    if start == -1:
        raise ValueError("No XML hierarchy found in uiautomator dump output")

    root = ET.fromstring(xml_text[start:])
    nodes: list[UiNode] = []
    for elem in root.iter("node"):
        raw_bounds = elem.attrib.get("bounds", "")
        if not raw_bounds:
            continue
        try:
            bounds = parse_bounds(raw_bounds)
        except ValueError:
            continue
        nodes.append(
            UiNode(
                resource_id=elem.attrib.get("resource-id", ""),
                class_name=elem.attrib.get("class", ""),
                package=elem.attrib.get("package", ""),
                text=elem.attrib.get("text", ""),
                content_desc=elem.attrib.get("content-desc", ""),
                bounds=bounds,
                clickable=elem.attrib.get("clickable", "false") == "true",
                visible_to_user=elem.attrib.get("visible-to-user", "true") == "true",
            )
        )
    return nodes


def find_by_id(nodes: Iterable[UiNode], full_id: str) -> list[UiNode]:
    return [n for n in nodes if n.matches_id(full_id)]


def find_first_by_id(nodes: Iterable[UiNode], full_id: str) -> UiNode | None:
    for n in nodes:
        if n.matches_id(full_id):
            return n
    return None


def find_thread_items(nodes: Iterable[UiNode]) -> list[UiNode]:
    """Find thread entries inside the Gemini left navigation drawer."""
    return [n for n in nodes if "thread_item" in n.resource_id]


def find_overlay_nodes(
    nodes: Iterable[UiNode],
    overlay_package: str = OVERLAY_PACKAGE_DEFAULT,
) -> list[UiNode]:
    return [n for n in nodes if n.package == overlay_package]


def safe_viewport(nodes: Iterable[UiNode]) -> Rect | None:
    """Compute [header.bottom, footer.top] safe viewport for clipBounds checks."""
    node_list = list(nodes)
    header = find_first_by_id(node_list, IDS["chat_header"])
    footer = find_first_by_id(node_list, IDS["chat_footer"])
    if not header or not footer:
        return None
    left = min(header.bounds.left, footer.bounds.left)
    right = max(header.bounds.right, footer.bounds.right)
    if footer.bounds.top <= header.bounds.bottom:
        return None
    return Rect(left=left, top=header.bounds.bottom, right=right, bottom=footer.bounds.top)


def is_streaming(nodes: Iterable[UiNode]) -> bool:
    return find_first_by_id(nodes, IDS["streaming_status"]) is not None


def filter_active_turn_calls(
    calls: Iterable[dict],
    active_turn_hash: str | None,
    streaming_baseline_call_id: int | None,
) -> list[dict]:
    """Mirror APK single-turn isolation rule used by STREAMING_CANVAS."""
    isolated: list[dict] = []
    for call in calls:
        binding = call.get("binding") or {}
        call_id = call.get("id")
        status = str(call.get("status", "")).upper()
        matches_turn = bool(active_turn_hash) and binding.get("turn_hash") == active_turn_hash
        after_baseline = (
            streaming_baseline_call_id is not None
            and isinstance(call_id, int)
            and call_id > streaming_baseline_call_id
        )
        if matches_turn or after_baseline or status == "RUNNING":
            isolated.append(call)
    return isolated
