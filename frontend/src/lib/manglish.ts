/**
 * Deterministic Malayalam Unicode (U+0D00-U+0D7F) -> Latin Manglish transliterator.
 * Used as a hard guarantee so chat bubbles / screen text NEVER display Malayalam script,
 * while raw Malayalam script can still be passed strictly to TTS for crisp ml-IN speech.
 */

const ML_SCRIPT_RE = /[\u0D00-\u0D7F]/;

const VOWELS: Record<string, string> = {
  'അ': 'a', 'ആ': 'aa', 'ഇ': 'i', 'ഈ': 'ee', 'ഉ': 'u', 'ഊ': 'oo',
  'ഋ': 'ru', 'എ': 'e', 'ഏ': 'e', 'ഐ': 'ai', 'ഒ': 'o', 'ഓ': 'o', 'ഔ': 'au',
};

const MATRAS: Record<string, string> = {
  'ാ': 'aa', 'ി': 'i', 'ീ': 'ee', 'ു': 'u', 'ൂ': 'oo',
  'ൃ': 'ru', 'െ': 'e', 'േ': 'e', 'ൈ': 'ai', 'ൊ': 'o', 'ോ': 'o', 'ൗ': 'au', 'ൌ': 'au',
};

const CONSONANTS: Record<string, string> = {
  'ക': 'k', 'ഖ': 'kh', 'ഗ': 'g', 'ഘ': 'gh', 'ങ': 'ng',
  'ച': 'ch', 'ഛ': 'chh', 'ജ': 'j', 'ഝ': 'jh', 'ഞ': 'nj',
  'ട': 't', 'ഠ': 'th', 'ഡ': 'd', 'ഢ': 'dh', 'ണ': 'n',
  'ത': 'th', 'ഥ': 'th', 'ദ': 'd', 'ധ': 'dh', 'ന': 'n', 'ഩ': 'n',
  'പ': 'p', 'ഫ': 'ph', 'ബ': 'b', 'ഭ': 'bh', 'മ': 'm',
  'യ': 'y', 'ര': 'r', 'റ': 'r', 'ല': 'l', 'ള': 'l', 'ഴ': 'zh',
  'വ': 'v', 'ശ': 'sh', 'ഷ': 'sh', 'സ': 's', 'ഹ': 'h',
};

const CHILLU: Record<string, string> = {
  'ൺ': 'n', 'ൻ': 'n', 'ർ': 'r', 'ൽ': 'l', 'ൾ': 'l', 'ൿ': 'k',
};

const DIGITS: Record<string, string> = {
  '൦': '0', '൧': '1', '൨': '2', '൩': '3', '൪': '4',
  '൫': '5', '൬': '6', '൭': '7', '൮': '8', '൯': '9',
};

const VIRAMA = '്';

export function hasMalayalamScript(text: string): boolean {
  return ML_SCRIPT_RE.test(text);
}

/** Converts Malayalam Unicode text into readable Latin-letter Manglish. */
export function malayalamToManglish(text: string): string {
  if (!hasMalayalamScript(text)) return text;
  const src = text
    .replace(/\u200c|\u200d/g, '')
    // Common frequent words read much more naturally than character-by-character output.
    .replace(/സുപ്രഭാതം/g, 'Suprabhatham')
    .replace(/കൊച്ചി/g, 'Kochi')
    .replace(/കേരളം/g, 'Keralam')
    .replace(/കേരള/g, 'Kerala')
    .replace(/വാർത്തകൾ/g, 'varthakal')
    .replace(/വാർത്ത/g, 'vartha')
    .replace(/കാലാവസ്ഥ/g, 'kalavastha')
    .replace(/ട്രാഫിക്/g, 'traffic')
    .replace(/റിമൈൻഡറുകൾ/g, 'reminders')
    .replace(/റിമൈൻഡർ/g, 'reminder')
    .replace(/അലാം/g, 'alarm')
    .replace(/ഇന്ന്/g, 'innu')
    .replace(/നാളെ/g, 'naale')
    .replace(/ഇന്നത്തെ/g, 'innathe')
    .replace(/രാവിലെ/g, 'ravile')
    .replace(/വൈകുന്നേരം/g, 'vaikunneram')
    .replace(/രാത്രി/g, 'rathri')
    .replace(/മഴ/g, 'mazha')
    .replace(/ചിലവ്/g, 'chilavu')
    .replace(/രൂപ/g, 'roopa')
    .replace(/ശതമാനം/g, '%')
    .replace(/ഡിഗ്രി/g, 'degree')
    .replace(/സെൽഷ്യസ്/g, 'C')
    .replace(/ഹ്യുമിഡിറ്റി/g, 'humidity')
    .replace(/കിലോമീറ്റർ/g, 'km')
    .replace(/മണിക്കൂറിൽ/g, 'km/h')
    .replace(/ശരി,/g, 'Sheri,')
    .replace(/ശരി/g, 'sheri')
    .replace(/ഇപ്പോൾ/g, 'ippol')
    .replace(/കഴിഞ്ഞുപോയി/g, 'kazhinjupoyi')
    .replace(/മനസ്സിലായില്ല/g, 'manassilayilla')
    .replace(/ഓർമ്മിപ്പിക്കാൻ/g, 'ormippikkan')
    .replace(/ഓർമ്മിപ്പിക്കാം/g, 'ormippikkam')
    .replace(/എഴുന്നേൽക്കുക/g, 'ezhunelkkuka')
    .replace(/എഴുന്നേറ്റു/g, 'ezhunettu')
    .replace(/കഴിയുന്നില്ല/g, 'kazhiyunnilla')
    .replace(/കഴിഞ്ഞില്ല/g, 'kazhinjilla')
    .replace(/ലഭ്യമല്ല/g, 'labhyamalla')
    .replace(/ഒന്നുമില്ല/g, 'onnumilla')
    .replace(/ആണ്/g, 'aanu')
    .replace(/ആയി/g, 'aayi')
    .replace(/ഉണ്ട്/g, 'undu')
    .replace(/ഇല്ല/g, 'illa')
    .replace(/വേണം/g, 'venam')
    .replace(/വേണ്ട/g, 'venda')
    .replace(/മതി/g, 'mathi')
    .replace(/അതെ/g, 'athe');

  let out = '';
  const chars = Array.from(src);
  for (let i = 0; i < chars.length; i++) {
    const ch = chars[i];
    const next = chars[i + 1] ?? '';

    if (VOWELS[ch]) {
      out += VOWELS[ch];
    } else if (CONSONANTS[ch]) {
      const base = CONSONANTS[ch];
      if (next === VIRAMA) {
        out += base;
        i += 1;
      } else if (MATRAS[next]) {
        out += base + MATRAS[next];
        i += 1;
      } else {
        // Handle doubled geminate consonant sound cleanly (no extra 'a' at word end).
        const isWordEnd = !next || /[\s.,!?;:()\-/"']/.test(next);
        out += isWordEnd ? base : base + 'a';
      }
    } else if (CHILLU[ch]) {
      out += CHILLU[ch];
    } else if (ch === 'ം') {
      out += 'm';
    } else if (ch === 'ഃ') {
      out += 'h';
    } else if (ch === VIRAMA) {
      // Skip stray virama.
    } else if (MATRAS[ch]) {
      out += MATRAS[ch];
    } else if (DIGITS[ch]) {
      out += DIGITS[ch];
    } else if (!ML_SCRIPT_RE.test(ch)) {
      out += ch;
    }
  }
  return out
    .replace(/([a-z])([A-Z])/g, '$1 $2')
    .replace(/\s+([.,!?;:])/g, '$1')
    .replace(/\s{2,}/g, ' ')
    .trim();
}

/** Guarantees screen/chat bubble text is always Latin Manglish (never Malayalam Unicode script). */
export function toDisplayManglish(text: string): string {
  return hasMalayalamScript(text) ? malayalamToManglish(text) : text;
}
