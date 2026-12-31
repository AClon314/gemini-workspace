interface GmXhrResponse {
  status: number;
  statusText: string;
  responseText: string;
  readyState: number;
}

interface GmXhrHandle {
  abort?: () => void;
}

interface GmXhrDetails {
  method: "GET" | "POST" | "OPTIONS";
  url: string;
  headers?: Record<string, string>;
  timeout?: number;
  onloadstart?: (res: GmXhrResponse) => void;
  onprogress?: (res: GmXhrResponse) => void;
  onreadystatechange?: (res: GmXhrResponse) => void;
  onload?: (res: GmXhrResponse) => void;
  onerror?: (res: GmXhrResponse) => void;
  ontimeout?: () => void;
  onabort?: () => void;
}

declare function GM_getValue<T>(key: string, defaultValue?: T): T;
declare function GM_setValue(key: string, value: unknown): void;
declare function GM_registerMenuCommand(name: string, callback: () => void): number | void;
declare function GM_xmlhttpRequest(details: GmXhrDetails): GmXhrHandle;
