import type {
  ActivityCallsResponse,
  FetchCallsParams,
  OpenEventStreamParams,
  SseFrame,
} from "@gemini-workspace/pi-mode-core";

export const STORAGE_KEY = "gw_pi_mode_config";
export const SSE_PORT_NAME = "gw-pi-sse";

export interface FetchCallsRequestMessage {
  type: "gw-pi:fetch-calls";
  params: FetchCallsParams;
}

export type FetchCallsResponseMessage =
  | { ok: true; data: ActivityCallsResponse }
  | { ok: false; error: string; status?: number };

export type PortToBackgroundMessage =
  | { type: "start"; streamId: string; params: OpenEventStreamParams }
  | { type: "stop"; streamId: string };

export type BackgroundToPortMessage =
  | { type: "open"; streamId: string }
  | { type: "frame"; streamId: string; frame: SseFrame }
  | { type: "error"; streamId: string; error: string; status?: number }
  | { type: "close"; streamId: string };

export type OffscreenCommandMessage =
  | { target: "gw-pi-offscreen"; type: "start"; streamId: string; params: OpenEventStreamParams }
  | { target: "gw-pi-offscreen"; type: "stop"; streamId: string };

export type OffscreenEventMessage =
  | { source: "gw-pi-offscreen"; type: "open"; streamId: string }
  | { source: "gw-pi-offscreen"; type: "frame"; streamId: string; frame: SseFrame }
  | { source: "gw-pi-offscreen"; type: "error"; streamId: string; error: string; status?: number }
  | { source: "gw-pi-offscreen"; type: "close"; streamId: string };
