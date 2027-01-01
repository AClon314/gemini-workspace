"""Minimal stdlib HTTP client for gemini-workspace activity & binding APIs."""

from __future__ import annotations

import json
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


class WorkspaceApiClient:
    def __init__(self, base_url: str, bearer_token: str = "", timeout: int = 10) -> None:
        self.base_url = base_url.rstrip("/")
        self.bearer_token = bearer_token
        self.timeout = timeout

    def _headers(self) -> dict[str, str]:
        headers = {"Accept": "application/json", "Content-Type": "application/json"}
        if self.bearer_token:
            headers["Authorization"] = f"Bearer {self.bearer_token}"
        return headers

    def get_calls(
        self,
        thread: str | None = None,
        turn: str | None = None,
    ) -> dict[str, Any]:
        params = {}
        if thread:
            params["thread"] = thread
        if turn:
            params["turn"] = turn
        query = f"?{urlencode(params)}" if params else ""
        url = f"{self.base_url}/web/api/calls{query}"
        req = Request(url, headers=self._headers(), method="GET")
        with urlopen(req, timeout=self.timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))

    def post_bindings(self, bindings: list[dict[str, Any]]) -> tuple[int, dict[str, Any]]:
        url = f"{self.base_url}/web/api/bindings"
        payload = json.dumps({"bindings": bindings}).encode("utf-8")
        req = Request(url, data=payload, headers=self._headers(), method="POST")
        try:
            with urlopen(req, timeout=self.timeout) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except HTTPError as err:
            body = err.read().decode("utf-8", errors="replace")
            try:
                parsed = json.loads(body)
            except json.JSONDecodeError:
                parsed = {"raw": body}
            return err.code, parsed

    def is_reachable(self) -> bool:
        try:
            self.get_calls()
            return True
        except (HTTPError, URLError, TimeoutError, OSError):
            return False
