import { describe, expect, it } from 'vitest';

import { normalizeWakeText, stripWakeWord } from './wakeWord';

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
