/**
 * Substring-based English and Malayalam wake word detection.
 *
 * Malayalam speech-to-text routinely attaches grammatical suffixes directly to
 * the wake word (e.g. "ആൾട്രോണിന്") and may place it mid-sentence, so anchored
 * or word-boundary matching misses valid triggers.
 */
// Match Malayalam stems anywhere (handles attached suffixes) and Latin wake variants
// including "ul tron" and fuzzy prefixes "ultra"/"ultron"/"ultran"/"altron" (e.g. "ultrasound").
const WAKE_STEM_PATTERN =
  '\\b(?:ul\\s+tron|(?:ultra|ultron|ultran|altron)[a-z]*)|ultron|ultran|altron|അൾട്ര|ആൾട്ര|അൽട്ര|ആൽട്ര|ട്രോൺ|ട്രോണ';

const WAKE_TOKEN_RE = new RegExp(
  `[^\\s,.!?;:…—–।-]*(?:${WAKE_STEM_PATTERN})[^\\s,.!?;:…—–।-]*[\\s,.!?;:…—–।-]*`,
  'iu',
);

const MEANINGFUL_TEXT_RE = /[a-z0-9\u0900-\u097f\u0d00-\u0d7f]/i;

/** Normalizes Unicode NFC and legacy ZWJ Malayalam chillu sequences while preserving Latin case. */
export function normalizeWakeText(text: string): string {
  return text
    .normalize('NFC')
    .replace(/\u0d23\u0d4d\u200d/g, '\u0d7a') // legacy ണ്‍ -> ൺ
    .replace(/\u0d32\u0d4d\u200d/g, '\u0d7d') // legacy ല്‍ -> ൽ
    .replace(/\u0d33\u0d4d\u200d/g, '\u0d7e') // legacy ള്‍ -> ൾ
    .replace(/[\u200c\u200d]/g, '');
}

/**
 * Matches a wake word substring anywhere in the normalized transcript.
 * Returns the remaining command text ("" if nothing meaningful remains after
 * removing the wake word token), or null if no wake word was found.
 */
export function stripWakeWord(text: string): string | null {
  const normalized = normalizeWakeText(text);
  const match = WAKE_TOKEN_RE.exec(normalized);
  if (!match) return null;
  const rest = (normalized.slice(0, match.index) + normalized.slice(match.index + match[0].length))
    .replace(/^[\s,.!?;:…—–।-]+/, '')
    .replace(/\s+/g, ' ')
    .trim();
  return MEANINGFUL_TEXT_RE.test(rest) ? rest : '';
}
