"""Pytest fixtures for Gemini Pi Overlay ADB E2E and offline tests."""

from __future__ import annotations

import os
import pytest

from helpers.adb import AdbClient
from helpers.api import WorkspaceApiClient
from helpers.ui_dump import OVERLAY_PACKAGE_DEFAULT


def pytest_configure(config: pytest.Config) -> None:
    config.option.verbose = max(config.option.verbose, 1)


@pytest.fixture(scope="session")
def adb_serial() -> str:
    return os.environ.get("PI_OVERLAY_ADB_SERIAL", "").strip()


@pytest.fixture(scope="session")
def overlay_package() -> str:
    return os.environ.get("PI_OVERLAY_PACKAGE", OVERLAY_PACKAGE_DEFAULT).strip()


@pytest.fixture(scope="session")
def adb(adb_serial: str) -> AdbClient:
    if not adb_serial:
        pytest.skip("PI_OVERLAY_ADB_SERIAL is not set (e.g. 172.22.2.3:33363)")
    client = AdbClient(serial=adb_serial)
    if not client.is_connected():
        client.connect()
    if not client.is_connected():
        pytest.skip(f"ADB device {adb_serial} is unreachable")
    return client


@pytest.fixture(scope="session")
def api_client() -> WorkspaceApiClient:
    base_url = os.environ.get("PI_OVERLAY_SERVER_URL", "http://127.0.0.1:7676").strip()
    token = os.environ.get("PI_OVERLAY_BEARER_TOKEN", "").strip()
    client = WorkspaceApiClient(base_url=base_url, bearer_token=token)
    if not client.is_reachable():
        pytest.skip(f"gemini-workspace backend unreachable at {base_url}")
    return client
