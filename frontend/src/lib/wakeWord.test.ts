import { describe, expect, it } from 'vitest';

import { ALIASES, matchWakeAlias, normalizeWakeText, stripWakeWord } from './wakeWord';

describe('stripWakeWord', () => {
  it('matches standalone Malayalam wake word', () => {
    expect(stripWakeWord('അൾട്രോ')).toBe('');
    expect(stripWakeWord('അൾട്രോൺ')).toBe('');
    expect(stripWakeWord('അൾട്രോ!')).toBe('');
  });

  it('matches Malayalam wake word with attached suffixes anywhere in the transcript', () => {
    expect(stripWakeWord('ആൾട്രോണിന് എന്ന് വിളിക്കുന്ന കേൾക്കുന്നില്ലേ')).toBe(
      'എന്ന് വിളിക്കുന്ന കേൾക്കുന്നില്ലേ',
    );
    expect(stripWakeWord('കേൾക്കുന്നുണ്ടോ അൾട്രോ?')).toBe('കേൾക്കുന്നുണ്ടോ');
    expect(stripWakeWord('അൽട്രാ എന്താ വാർത്ത')).toBe('എന്താ വാർത്ത');
    expect(stripWakeWord('ആൽട്രോൺ')).toBe('');
    expect(stripWakeWord('ഇന്ന് ട്രോൺ സമയം')).toBe('ഇന്ന് സമയം');
    expect(stripWakeWord('എവിടെയാ ട്രോണേ')).toBe('എവിടെയാ');
  });

  it('matches English variants case-insensitively and strips the wake word', () => {
    expect(stripWakeWord('Ultron innu mazha peyyumo')).toBe('innu mazha peyyumo');
    expect(stripWakeWord('Ultron, innu mazha peyyumo')).toBe('innu mazha peyyumo');
    expect(stripWakeWord('ULTRAN what time is it?')).toBe('what time is it?');
    expect(stripWakeWord('altron')).toBe('');
    expect(stripWakeWord('ALTRON...')).toBe('');
    expect(stripWakeWord('ultra')).toBe('');
    expect(stripWakeWord('ultrasound I')).toBe('I');
    expect(stripWakeWord('ul tron')).toBe('');
    expect(stripWakeWord('ul tron, what time is it?')).toBe('what time is it?');
    expect(stripWakeWord('altronics hello')).toBe('hello');
  });

  it('matches Vosk phonetic ALIASES as whole utterances only and reports alias name', () => {
    for (const alias of ALIASES) {
      expect(stripWakeWord(alias)).toBe('');
      expect(matchWakeAlias(alias)).toBe(alias);
    }
    expect(ALIASES).toContain('our group');
    expect(matchWakeAlias('our group')).toBe('our group');
    expect(matchWakeAlias('Our Group!')).toBe('our group');
    expect(matchWakeAlias('All Gone.')).toBe('all gone');
    expect(matchWakeAlias("I've done!")).toBe("i've done");
    expect(matchWakeAlias('I\u2019ve done')).toBe("i've done");
    expect(matchWakeAlias('ive done')).toBe("i've done");
    expect(matchWakeAlias('Our Gun?')).toBe('our gun');
    // Substring sentences containing an alias must NOT match.
    expect(stripWakeWord('he said our group yesterday')).toBeNull();
    expect(stripWakeWord('he said all gone yesterday')).toBeNull();
    expect(stripWakeWord('i have done my homework')).toBeNull();
    expect(stripWakeWord('my argon tank is empty')).toBeNull();
    expect(stripWakeWord('she saw our drone flying')).toBeNull();
    // Single common words must never trigger.
    for (const word of ['on', 'gone', 'how', 'our', 'have', 'done']) {
      expect(ALIASES).not.toContain(word);
      expect(stripWakeWord(word)).toBeNull();
    }
  });

  it('does not match unrelated transcripts', () => {
    expect(stripWakeWord('innu mazha peyyumo')).toBeNull();
    expect(stripWakeWord('ഇന്ന് മഴ പെയ്യുമോ')).toBeNull();
    expect(stripWakeWord('hello world')).toBeNull();
    expect(stripWakeWord('adult world')).toBeNull();
    expect(stripWakeWord('culture shock')).toBeNull();
  });

  it('normalizes legacy ZWJ Malayalam chillu characters', () => {
    const legacy = 'ആള\u0d4d\u200dട്രോണിന് എന്ന്';
    expect(normalizeWakeText(legacy)).toBe('ആൾട്രോണിന് എന്ന്');
    expect(stripWakeWord(legacy)).toBe('എന്ന്');
  });

  it('returns empty string when only punctuation remains', () => {
    expect(stripWakeWord(', അൾട്രോ ...')).toBe('');
  });
});
