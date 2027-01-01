import en from "../locales/en.json" with { type: "json" };
import zhCN from "../locales/zh-CN.json" with { type: "json" };

export type Locale = "en" | "zh-CN";
export type MessageKey = keyof typeof en;
export type Params = Record<string, string | number>;

type ExtractPlaceholders<S extends string> =
  S extends `${string}{${infer P}}${infer Rest}`
    ? P | ExtractPlaceholders<Rest>
    : never;

export type ParamsFor<K extends MessageKey> =
  [ExtractPlaceholders<(typeof en)[K]>] extends [never]
    ? undefined
    : Record<ExtractPlaceholders<(typeof en)[K]>, string | number>;

const PLACEHOLDER_RE = /\{([a-zA-Z0-9_]+)\}/g;

export const dictionaries: Record<Locale, Record<MessageKey, string>> = {
  en,
  "zh-CN": zhCN,
};

export function normalizeLocale(input?: string | null): Locale {
  if (!input) return "en";
  const lower = input.trim().toLowerCase();
  if (lower.startsWith("zh")) return "zh-CN";
  return "en";
}

export function formatMessage(template: string, params?: Params): string {
  if (!params) return template;
  return template.replace(PLACEHOLDER_RE, (match, name: string) =>
    Object.prototype.hasOwnProperty.call(params, name) ? String(params[name]) : match,
  );
}

export function t<K extends MessageKey>(
  key: K,
  params?: ParamsFor<K>,
  locale: Locale = "en",
): string {
  const dict = dictionaries[locale] ?? dictionaries.en;
  const template = dict[key] ?? dictionaries.en[key] ?? key;
  return formatMessage(template, params as Params | undefined);
}

export function createI18n(defaultLocale: Locale = "en") {
  let current: Locale = defaultLocale;
  return {
    getLocale: (): Locale => current,
    setLocale: (locale?: string | null): Locale => {
      current = normalizeLocale(locale);
      return current;
    },
    t: <K extends MessageKey>(key: K, params?: ParamsFor<K>, locale?: Locale): string =>
      t(key, params, locale ? normalizeLocale(locale) : current),
  };
}
