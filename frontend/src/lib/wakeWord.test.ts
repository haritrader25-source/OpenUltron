import { describe, expect, it } from 'vitest';

import { ALIASES, GRAMMAR_PHRASES, extractOneShotWake, matchWakeAlias, normalizeWakeText, resolveHeardCommand, stripWakeWord } from './wakeWord';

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

  it('matches primary friday, vision, jarvis and Vosk ALIASES as whole utterances only', () => {
    for (const alias of ALIASES) {
      expect(stripWakeWord(alias)).toBe('');
      expect(matchWakeAlias(alias)).toBe(alias);
    }
    expect(matchWakeAlias('Friday')).toBe('friday');
    expect(matchWakeAlias('Hey Friday!')).toBe('hey friday');
    expect(matchWakeAlias('Vision.')).toBe('vision');
    expect(matchWakeAlias('Hey Vision')).toBe('hey vision');
    expect(matchWakeAlias('Jarvis')).toBe('jarvis');
    expect(matchWakeAlias('Hey Jarvis')).toBe('hey jarvis');
    expect(matchWakeAlias('jar vis')).toBe('jar vis');
    expect(matchWakeAlias('char vis')).toBe('char vis');
    expect(ALIASES).toContain('our group');
    expect(matchWakeAlias('our group')).toBe('our group');
    expect(matchWakeAlias('Our Group!')).toBe('our group');
    expect(matchWakeAlias('All Gone.')).toBe('all gone');
    expect(matchWakeAlias("I've done!")).toBe("i've done");
    expect(matchWakeAlias('I\u2019ve done')).toBe("i've done");
    expect(matchWakeAlias('ive done')).toBe("i've done");
    expect(matchWakeAlias('Our Gun?')).toBe('our gun');
    // Grammar list ends with [unk] and starts with the primary wake words.
    expect(GRAMMAR_PHRASES.slice(0, 6)).toEqual([
      'friday',
      'hey friday',
      'vision',
      'hey vision',
      'jarvis',
      'hey jarvis',
    ]);
    expect(GRAMMAR_PHRASES[GRAMMAR_PHRASES.length - 1]).toBe('[unk]');
    // Longer sentences containing primary wake words or aliases must NOT match.
    expect(stripWakeWord('let us meet on friday')).toBeNull();
    expect(stripWakeWord('friday meeting at 5')).toBeNull();
    expect(stripWakeWord('friday [unk]')).toBeNull();
    expect(stripWakeWord('[unk] friday')).toBeNull();
    expect(stripWakeWord('[unk]')).toBeNull();
    expect(stripWakeWord('my vision is blurry')).toBeNull();
    expect(stripWakeWord('call jarvis later')).toBeNull();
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

describe('resolveHeardCommand (manualTap acceptance tests)', () => {
  it('1. Wake ON, no tap, say Friday then command -> wake_only then command accepted', () => {
    expect(
      resolveHeardCommand({ raw: 'Friday', wakeWordEnabled: true, awake: false, manualTap: false }),
    ).toEqual({ action: 'wake_only' });
    expect(
      resolveHeardCommand({ raw: 'what time is it', wakeWordEnabled: true, awake: true, manualTap: false }),
    ).toEqual({ action: 'accept', command: 'what time is it', stripped: false });
  });

  it('2. Wake ON, tap mic, say command directly -> accepted, gate skipped', () => {
    expect(
      resolveHeardCommand({ raw: 'what time is it', wakeWordEnabled: true, awake: false, manualTap: true }),
    ).toEqual({
      action: 'accept',
      command: 'what time is it',
      log: 'tap:manual gate:skipped',
      stripped: false,
    });
  });

  it('3. Wake ON, tap mic, say Friday <command> -> accepted, wake word stripped', () => {
    expect(
      resolveHeardCommand({ raw: 'Friday what time is it', wakeWordEnabled: true, awake: false, manualTap: true }),
    ).toEqual({
      action: 'accept',
      command: 'what time is it',
      log: 'tap:manual gate:skipped',
      stripped: true,
    });
    expect(
      resolveHeardCommand({ raw: 'Hey Friday, turn on the light', wakeWordEnabled: true, awake: false, manualTap: true }),
    ).toEqual({
      action: 'accept',
      command: 'turn on the light',
      log: 'tap:manual gate:skipped',
      stripped: true,
    });
  });

  it('4. Wake OFF, tap mic, say command -> accepted', () => {
    expect(
      resolveHeardCommand({ raw: 'hello there', wakeWordEnabled: false, awake: false, manualTap: true }),
    ).toEqual({
      action: 'accept',
      command: 'hello there',
      log: 'tap:manual gate:skipped',
      stripped: false,
    });
  });

  it('still rejects ambient non-tap speech without wake word when Wake is ON', () => {
    const res = resolveHeardCommand({
      raw: 'let us meet on friday',
      wakeWordEnabled: true,
      awake: false,
      manualTap: false,
    });
    expect(res.action).toBe('ignore');
  });
});

describe('extractOneShotWake', () => {
  it('extracts clear trailing command for one-shot wake phrases', () => {
    expect(extractOneShotWake('Ultron time ethra aayi')).toEqual({
      kind: 'oneshot',
      alias: 'ultron',
      command: 'time ethra aayi',
    });
    expect(extractOneShotWake('argon time ethra aayi')).toEqual({
      kind: 'oneshot',
      alias: 'argon',
      command: 'time ethra aayi',
    });
    expect(extractOneShotWake('Hey Friday what is the weather')).toEqual({
      kind: 'oneshot',
      alias: 'hey friday',
      command: 'what is the weather',
    });
  });

  it('falls back on [unk], short, or filler trailing text', () => {
    expect(extractOneShotWake('ultron [unk] [unk]')?.kind).toBe('fallback');
    expect(extractOneShotWake('ultron um')?.kind).toBe('fallback');
    expect(extractOneShotWake('altron hi')?.kind).toBe('fallback');
  });

  it('returns wake_only for standalone wake words and null for bare friday in sentences', () => {
    expect(extractOneShotWake('Ultron')).toEqual({ kind: 'wake_only', alias: 'Ultron' });
    expect(extractOneShotWake('Friday')).toEqual({ kind: 'wake_only', alias: 'friday' });
    expect(extractOneShotWake('friday meeting at 5')).toBeNull();
    expect(extractOneShotWake('let us meet on friday')).toBeNull();
    expect(extractOneShotWake('friday [unk]')).toBeNull();
  });
});
