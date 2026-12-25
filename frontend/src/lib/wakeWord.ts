/**
 * Substring-based English and Malayalam wake word detection.
 *
 * Malayalam speech-to-text routinely attaches grammatical suffixes directly to
 * the wake word (e.g. "ആൾട്രോണിന്") and may place it mid-sentence, so anchored
 * or word-boundary matching misses valid triggers.
 */
/**
 * Single editable list of whole-utterance wake words and Vosk phonetic aliases.
 * Matched as WHOLE UTTERANCES ONLY (never as substrings) after lowercasing and
 * stripping punctuation/apostrophes. Never add single common words (on, gone, how, our, have, done).
 * Keep in sync with ALIASES in WakeWordService.kt.
 */
export const ALIASES: readonly string[] = [
  // Primary wake words
  'friday',
  'hey friday',
  'vision',
  'hey vision',
  // Jarvis + requested and predicted Vosk small-en variants
  'jarvis',
  'hey jarvis',
  'jar vis',
  'char vis',
  'hey jar vis',
  'hey char vis',
  'jar viz',
  'char viz',
  'jar this',
  'jar miss',
  'jar bus',
  'jar his',
  'jar is',
  'jar vish',
  'char vish',
  'jarv is',
  'jarves',
  'jervis',
  'hey jervis',
  'gervis',
  'darvis',
  'tarvis',
  'jar vice',
  'char vice',
  'jar face',
  'jar base',
  'jar fish',
  // Existing Ultron aliases (requested)
  'all gone',
  'are done',
  'our gun',
  'are gun',
  'how gone',
  "i've done",
  'have done',
  'al gone',
  'old ron',
  'ultra on',
  'ultra one',
  'all tron',
  'ul tron',
  'altron',
  'oltron',
  'argon',
  'our drone',
  'how drone',
  'all drone',
  'our trunk',
  'how trunk',
  'our chrome',
  'how chrome',
  'our prone',
  'al prone',
  // Existing Ultron aliases (additional plausible UL-tron variants)
  'al drone',
  'al trunk',
  'al chrome',
  'al drawn',
  'all drawn',
  'our drawn',
  'all trunk',
  'all chrome',
  'all prone',
  'are drone',
  'are trunk',
  'are chrome',
  'are prone',
  'old drone',
  'all ron',
  'our ron',
  'alt ron',
  'el tron',
  'eltron',
  'alltron',
  'iltron',
  'ultron one',
  'ultra run',
  'altron one',
  'al gun',
  'al tron',
  'ol tron',
  'our gone',
  'our group',
  'how gun',
  'how prone',
] as const;

export const GRAMMAR_PHRASES: readonly string[] = [...ALIASES, '[unk]'] as const;

/** Normalizes Unicode NFC and legacy ZWJ Malayalam chillu sequences while preserving Latin case. */
export function normalizeWakeText(text: string): string {
  return text
    .normalize('NFC')
    .replace(/\u0d23\u0d4d\u200d/g, '\u0d7a') // legacy ണ്‍ -> ൺ
    .replace(/\u0d32\u0d4d\u200d/g, '\u0d7d') // legacy ല്‍ -> ൽ
    .replace(/\u0d33\u0d4d\u200d/g, '\u0d7e') // legacy ള്‍ -> ൾ
    .replace(/[\u200c\u200d]/g, '');
}

/** Normalizes text for strict whole-utterance ALIASES comparison (lowercase, trim, no punctuation/apostrophes). */
export function normalizeAliasKey(text: string): string {
  return normalizeWakeText(text)
    .toLowerCase()
    .replace(/['’`´]/g, '')
    .replace(/[^a-z0-9\s]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

const ALIAS_MAP = new Map<string, string>(ALIASES.map((a) => [normalizeAliasKey(a), a]));

// Match Malayalam stems anywhere (handles attached suffixes) and primary Latin wake variants.
const WAKE_STEM_PATTERN =
  '\\b(?:ul\\s+tron|(?:ultra|ultron|ultran|altron)[a-z]*)|ultron|ultran|altron|അൾട്ര|ആൾട്ര|അൽട്ര|ആൽട്ര|ട്രോൺ|ട്രോണ';

const WAKE_TOKEN_RE = new RegExp(
  `[^\\s,.!?;:…—–।-]*(?:${WAKE_STEM_PATTERN})[^\\s,.!?;:…—–।-]*[\\s,.!?;:…—–।-]*`,
  'iu',
);

const MEANINGFUL_TEXT_RE = /[a-z0-9\u0900-\u097f\u0d00-\u0d7f]/i;

/** Returns the matched alias/token label (e.g. "our group" or "Ultron"), or null if no match. */
export function matchWakeAlias(text: string): string | null {
  const normalized = normalizeWakeText(text);
  const aliasKey = normalizeAliasKey(normalized);
  const exact = aliasKey ? ALIAS_MAP.get(aliasKey) : undefined;
  if (exact) return exact;
  const match = WAKE_TOKEN_RE.exec(normalized);
  if (match) return match[0].trim().replace(/[,.!?;:…—–।-]+$/g, '');
  return null;
}

/**
 * Matches either a whole-utterance phonetic alias from ALIASES or a primary
 * English/Malayalam wake token. Returns remaining command text ("" if only the
 * wake phrase was said), or null if no wake word was found.
 */
export function stripWakeWord(text: string): string | null {
  const normalized = normalizeWakeText(text);
  const aliasKey = normalizeAliasKey(normalized);
  if (aliasKey && ALIAS_MAP.has(aliasKey)) return '';
  const match = WAKE_TOKEN_RE.exec(normalized);
  if (!match) return null;
  const rest = (normalized.slice(0, match.index) + normalized.slice(match.index + match[0].length))
    .replace(/^[\s,.!?;:…—–।-]+/, '')
    .replace(/\s+/g, ' ')
    .trim();
  return MEANINGFUL_TEXT_RE.test(rest) ? rest : '';
}

export type HeardDecision =
  | { action: 'accept'; command: string; log?: string; stripped?: boolean }
  | { action: 'wake_only'; log?: string }
  | { action: 'ignore'; reason: string; log?: string };

// Longest-first so "hey friday" strips before "friday", etc.
const LEADING_WAKE_PREFIXES: readonly string[] = [...ALIASES].sort((a, b) => b.length - a.length);

/**
 * Strips a leading wake word prefix for manual mic taps (e.g. "Friday what time is it" -> "what time is it").
 * Ambient Vosk matching remains strict whole-utterance only via ALIAS_MAP.
 */
export function stripLeadingWakeWord(text: string): string | null {
  const normalized = normalizeWakeText(text);
  const trimmed = normalized.replace(/^[\s,.!?;:…—–।-]+/, '');
  for (const alias of LEADING_WAKE_PREFIXES) {
    const escaped = alias
      .replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
      .replace(/['’`´]/g, "['’`´]?")
      .replace(/\s+/g, '\\s+');
    const re = new RegExp(`^${escaped}(?=$|[\\s,.!?;:…—–।-]+)[\\s,.!?;:…—–।-]*`, 'i');
    const m = re.exec(trimmed);
    if (m) {
      const rest = trimmed.slice(m[0].length).replace(/^[\s,.!?;:…—–।-]+/, '').trim();
      return MEANINGFUL_TEXT_RE.test(rest) ? rest : '';
    }
  }
  return stripWakeWord(trimmed);
}

/**
 * Shared wake-word gate used by handleHeard().
 * When manualTap=true, the wake-word gate is ALWAYS skipped regardless of wakeWordEnabled,
 * while an optional leading wake phrase ("Friday <command>") is still stripped cleanly.
 */
export function resolveHeardCommand(input: {
  raw: string;
  wakeWordEnabled: boolean;
  awake: boolean;
  manualTap: boolean;
}): HeardDecision {
  const said = input.raw.trim();
  if (!said) return { action: 'ignore', reason: 'empty' };

  if (input.manualTap) {
    const stripped = stripLeadingWakeWord(said);
    if (stripped !== null) {
      if (!stripped) return { action: 'wake_only', log: 'tap:manual gate:skipped' };
      return { action: 'accept', command: stripped, log: 'tap:manual gate:skipped', stripped: true };
    }
    return { action: 'accept', command: said, log: 'tap:manual gate:skipped', stripped: false };
  }

  if (said.length < 2 || /^(thank you\.?|you\.?|bye\.?|\.+)$/i.test(said)) {
    return { action: 'ignore', reason: 'sounded like noise' };
  }
  if (input.wakeWordEnabled) {
    const stripped = stripWakeWord(said);
    if (!input.awake && stripped === null) {
      return { action: 'ignore', reason: 'no wake word — turn it off in Settings to talk freely' };
    }
    if (stripped !== null) {
      if (!stripped) return { action: 'wake_only' };
      return { action: 'accept', command: stripped, stripped: true };
    }
  }
  return { action: 'accept', command: said, stripped: false };
}

export type OneShotResult =
  | { kind: 'wake_only'; alias: string }
  | { kind: 'oneshot'; alias: string; command: string }
  | { kind: 'fallback'; alias: string; trailing: string; reason: string };

// Phrases allowed to trigger one-shot trailing commands in one breath.
// Bare single common words like "friday", "vision", "jarvis" stay whole-utterance only
// so sentences like "friday meeting at 5" never trigger a false wake.
const ONESHOT_PREFIXES: readonly string[] = [
  'hey friday',
  'hey vision',
  'hey jarvis',
  'hey jar vis',
  'hey char vis',
  'hey jervis',
  'ultron one',
  'altron one',
  'ultra run',
  'ultra one',
  'ultra on',
  'ul tron',
  'all tron',
  'al tron',
  'ol tron',
  'el tron',
  'alt ron',
  'ultron',
  'ultran',
  'altron',
  'oltron',
  'eltron',
  'alltron',
  'iltron',
  'argon',
  'our group',
  'our gun',
  'our drone',
  'our trunk',
  'our chrome',
  'our prone',
].sort((a, b) => b.length - a.length);

const FILLER_ONLY_RE = /^(?:uh+|um+|er+|ah+|eh+|hmm+|hm+|oh+|a|i|the|to|and|or)$/i;

/** Returns true when trailing words look like an executable command rather than noise/garbled Malayalam. */
export function isClearOneShotCommand(trailing: string): { clear: boolean; reason: string } {
  const cleaned = trailing.replace(/^[\s,.!?;:…—–।-]+|[\s,.!?;:…—–।-]+$/g, '').trim();
  if (!cleaned) return { clear: false, reason: 'empty' };
  if (/\[unk\]|\bunk\b/i.test(cleaned)) return { clear: false, reason: 'unk_garbled' };
  const words = cleaned.split(/\s+/).filter(Boolean);
  const letters = cleaned.replace(/[^a-z0-9\u0d00-\u0d7f]/gi, '');
  if (letters.length < 4) return { clear: false, reason: 'too_short' };
  if (words.length === 1 && FILLER_ONLY_RE.test(words[0])) return { clear: false, reason: 'filler' };
  return { clear: true, reason: 'ok' };
}

/**
 * Checks whether a transcript is a whole-utterance wake word or a one-shot
 * "<wake> <command>" utterance. Returns null if no wake match.
 */
export function extractOneShotWake(raw: string): OneShotResult | null {
  const normalized = normalizeWakeText(raw);
  const aliasKey = normalizeAliasKey(normalized);
  if (!aliasKey || aliasKey === 'unk') return null;

  // 1. Exact whole-utterance wake match (includes bare friday, vision, jarvis, and all Ultron aliases).
  const exact = ALIAS_MAP.get(aliasKey);
  if (exact) return { kind: 'wake_only', alias: exact };

  // 2. Leading one-shot prefix (only unmistakable assistant invocations, never bare "friday").
  const trimmed = normalized.replace(/^[\s,.!?;:…—–।-]+/, '');
  for (const prefix of ONESHOT_PREFIXES) {
    const escaped = prefix
      .replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
      .replace(/['’`´]/g, "['’`´]?")
      .replace(/\s+/g, '\\s+');
    const re = new RegExp(`^${escaped}(?=[\\s,.!?;:…—–।-]+)(.*)$`, 'is');
    const m = re.exec(trimmed);
    if (m) {
      const trailing = m[1].replace(/^[\s,.!?;:…—–।-]+/, '').replace(/\s+/g, ' ').trim();
      if (!trailing) return { kind: 'wake_only', alias: prefix };
      const check = isClearOneShotCommand(trailing);
      if (check.clear) {
        return { kind: 'oneshot', alias: prefix, command: trailing };
      }
      return { kind: 'fallback', alias: prefix, trailing, reason: check.reason };
    }
  }

  // 3. Malayalam primary stem fallback (existing behavior).
  const mlMatch = WAKE_TOKEN_RE.exec(normalized);
  if (mlMatch) {
    const token = mlMatch[0].trim().replace(/[,.!?;:…—–।-]+$/g, '');
    const rest = (normalized.slice(0, mlMatch.index) + normalized.slice(mlMatch.index + mlMatch[0].length))
      .replace(/^[\s,.!?;:…—–।-]+/, '')
      .replace(/\s+/g, ' ')
      .trim();
    if (!MEANINGFUL_TEXT_RE.test(rest)) return { kind: 'wake_only', alias: token };
    const check = isClearOneShotCommand(rest);
    if (check.clear) return { kind: 'oneshot', alias: token, command: rest };
    return { kind: 'fallback', alias: token, trailing: rest, reason: check.reason };
  }

  return null;
}
