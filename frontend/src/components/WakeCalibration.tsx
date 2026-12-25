import { useEffect, useMemo, useState, type CSSProperties } from 'react';
import { runWakeCalibration, getWakeStatus, type WakeStatus } from '../lib/phone';

const ULTRON_TARGET = 5;
const NOISE_DURATION_S = 30;

type Step = 'intro' | 'ultron' | 'noise' | 'done';

type Props = {
  initialStatus: WakeStatus | null;
  onStatus: (st: WakeStatus) => void;
  onClose: () => void;
};

function parseJsonArray<T>(raw?: string): T[] {
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw) as unknown;
    return Array.isArray(parsed) ? (parsed as T[]) : [];
  } catch {
    return [];
  }
}

export function WakeCalibration({ initialStatus, onStatus, onClose }: Props) {
  const [step, setStep] = useState<Step>('intro');
  const [status, setStatus] = useState<WakeStatus | null>(initialStatus);
  const [secondsLeft, setSecondsLeft] = useState<number>(NOISE_DURATION_S);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const ultronScores = useMemo(() => parseJsonArray<number>(status?.calUltronScoresJson), [status?.calUltronScoresJson]);
  const ultronWords = useMemo(() => parseJsonArray<string>(status?.calUltronWordsJson), [status?.calUltronWordsJson]);
  const noiseMax = status?.calNoiseMaxScore ?? 0;
  const noiseWord = status?.calNoiseMaxWord || '';
  const noiseHits = status?.calNoiseHits ?? 0;
  const lastEvent = status?.calLastEvent || '';
  const currentThreshold = status?.activeThreshold ?? 0.72;
  const isCalibrated = (status?.calibratedThreshold ?? -1) > 0;

  const summary = useMemo(() => {
    const minU = ultronScores.length ? Math.min(...ultronScores) : null;
    const avgU = ultronScores.length ? ultronScores.reduce((a, b) => a + b, 0) / ultronScores.length : null;
    let suggested = currentThreshold;
    let overlap = false;
    if (minU != null && minU > noiseMax) {
      suggested = (minU + noiseMax) / 2;
    } else if (avgU != null && avgU > noiseMax) {
      suggested = (avgU + noiseMax) / 2;
      overlap = true;
    } else if (minU != null) {
      suggested = Math.min(0.95, Math.max(0.3, minU * 0.92));
      overlap = true;
    }
    suggested = Math.round(Math.min(0.98, Math.max(0.3, suggested)) * 100) / 100;
    return { minU, avgU, suggested, overlap };
  }, [ultronScores, noiseMax, currentThreshold]);

  // Poll native calibration status live while recording.
  useEffect(() => {
    if (step !== 'ultron' && step !== 'noise') return;
    let cancelled = false;
    const id = window.setInterval(() => {
      void getWakeStatus()
        .then((st) => {
          if (cancelled) return;
          setStatus(st);
          onStatus(st);
        })
        .catch(() => undefined);
    }, 250);
    return () => {
      cancelled = true;
      window.clearInterval(id);
    };
  }, [step, onStatus]);

  // Auto-advance Step 1 once 5 Ultron samples are captured.
  useEffect(() => {
    if (step === 'ultron' && ultronScores.length >= ULTRON_TARGET) {
      const t = window.setTimeout(() => {
        void startNoise();
      }, 650);
      return () => window.clearTimeout(t);
    }
    return undefined;
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [step, ultronScores.length]);

  // 30s countdown during Step 2 (random talk).
  useEffect(() => {
    if (step !== 'noise') return;
    setSecondsLeft(NOISE_DURATION_S);
    const id = window.setInterval(() => {
      setSecondsLeft((s) => {
        if (s <= 1) {
          window.clearInterval(id);
          void finishNoise();
          return 0;
        }
        return s - 1;
      });
    }, 1000);
    return () => window.clearInterval(id);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [step]);

  // Ensure calibration mode is always turned off if the screen is dismissed.
  useEffect(() => {
    return () => {
      void runWakeCalibration('off').catch(() => undefined);
    };
  }, []);

  const call = async (action: 'ultron' | 'noise' | 'off' | 'apply' | 'reset') => {
    setBusy(true);
    setError('');
    try {
      const st = await runWakeCalibration(action);
      setStatus(st);
      onStatus(st);
      return st;
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
      return null;
    } finally {
      setBusy(false);
    }
  };

  const startUltron = async () => {
    const st = await call('ultron');
    if (st) setStep('ultron');
  };

  const startNoise = async () => {
    const st = await call('noise');
    if (st) setStep('noise');
  };

  const finishNoise = async () => {
    const st = await call('off');
    if (st) setStep('done');
  };

  const applyThreshold = async () => {
    const st = await call('apply');
    if (st) onClose();
  };

  const resetThreshold = async () => {
    const st = await call('reset');
    if (st) setStep('intro');
  };

  const handleClose = () => {
    void runWakeCalibration('off').catch(() => undefined);
    onClose();
  };

  return (
    <div
      role="dialog"
      aria-modal="true"
      aria-label="Wake word calibration"
      style={{
        position: 'fixed',
        inset: 0,
        zIndex: 1200,
        background: 'rgba(10, 8, 12, 0.92)',
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'center',
        padding: 18,
        backdropFilter: 'blur(10px)',
      }}
    >
      <div
        style={{
          width: '100%',
          maxWidth: 400,
          borderRadius: 18,
          border: '1px solid rgba(255,255,255,0.14)',
          background: 'rgba(22, 18, 24, 0.98)',
          color: '#f5ecea',
          padding: 20,
          display: 'flex',
          flexDirection: 'column',
          gap: 14,
          boxShadow: '0 24px 60px rgba(0,0,0,0.55)',
        }}
      >
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <strong style={{ fontSize: 16 }}>Wake Calibration</strong>
          <button
            type="button"
            onClick={handleClose}
            style={{
              background: 'transparent',
              border: '1px solid rgba(255,255,255,0.18)',
              color: '#f5ecea',
              borderRadius: 999,
              padding: '4px 10px',
              fontSize: 12,
              cursor: 'pointer',
            }}
          >
            Close
          </button>
        </div>

        <p style={{ margin: 0, fontSize: 12, opacity: 0.78 }}>
          Active threshold: <b>{currentThreshold.toFixed(2)}</b> ({isCalibrated ? 'calibrated' : status?.wakeSensitivity || 'medium'})
        </p>

        {error && <p style={{ margin: 0, fontSize: 12, color: '#ff9b9b' }}>{error}</p>}

        {step === 'intro' && (
          <>
            <p style={{ margin: 0, fontSize: 13, lineHeight: 1.5 }}>
              Two quick steps set the exact threshold between your voice and background talk:
              <br />1. Say <b>“Ultron”</b> {ULTRON_TARGET} times with a short pause between each.
              <br />2. Talk randomly for {NOISE_DURATION_S}s (without saying Ultron).
            </p>
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <button
                type="button"
                disabled={busy}
                onClick={startUltron}
                style={btnPrimary}
              >
                Start calibration
              </button>
              {isCalibrated && (
                <button type="button" disabled={busy} onClick={resetThreshold} style={btnSecondary}>
                  Reset to preset
                </button>
              )}
            </div>
          </>
        )}

        {step === 'ultron' && (
          <>
            <p style={{ margin: 0, fontSize: 14 }}>
              Step 1/2: Say <b>“Ultron”</b> in your normal voice ({ultronScores.length}/{ULTRON_TARGET})
            </p>
            <div style={barTrack}>
              <div style={{ ...barFill, width: `${Math.min(100, (ultronScores.length / ULTRON_TARGET) * 100)}%` }} />
            </div>
            <div style={panel}>
              {ultronScores.length === 0 ? (
                <span style={{ opacity: 0.7 }}>Waiting for first “Ultron”…</span>
              ) : (
                ultronScores.map((sc, i) => (
                  <div key={i} style={{ fontSize: 12 }}>
                    #{i + 1}: <b>{sc.toFixed(2)}</b> ({ultronWords[i] || 'match'})
                  </div>
                ))
              )}
              {lastEvent && <div style={{ marginTop: 6, fontSize: 11, opacity: 0.75 }}>{lastEvent}</div>}
            </div>
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <button
                type="button"
                disabled={busy || ultronScores.length === 0}
                onClick={startNoise}
                style={btnPrimary}
              >
                Next: Random talk ({NOISE_DURATION_S}s)
              </button>
              <button type="button" disabled={busy} onClick={startUltron} style={btnSecondary}>
                Restart
              </button>
            </div>
          </>
        )}

        {step === 'noise' && (
          <>
            <p style={{ margin: 0, fontSize: 14 }}>
              Step 2/2: Talk normally for <b>{secondsLeft}s</b> (don’t say Ultron)
            </p>
            <div style={barTrack}>
              <div style={{ ...barFill, width: `${((NOISE_DURATION_S - secondsLeft) / NOISE_DURATION_S) * 100}%` }} />
            </div>
            <div style={panel}>
              <div style={{ fontSize: 12 }}>
                Ultron samples: <b>{ultronScores.map((s) => s.toFixed(2)).join(', ') || 'none'}</b>
              </div>
              <div style={{ fontSize: 12, marginTop: 4 }}>
                Random talk max score: <b>{noiseMax.toFixed(2)}</b>
                {noiseWord ? ` (“${noiseWord}”)` : ''} · hits: {noiseHits}
              </div>
              {lastEvent && <div style={{ marginTop: 6, fontSize: 11, opacity: 0.75 }}>{lastEvent}</div>}
            </div>
            <button type="button" disabled={busy} onClick={finishNoise} style={btnSecondary}>
              Stop early & review
            </button>
          </>
        )}

        {step === 'done' && (
          <>
            <p style={{ margin: 0, fontSize: 14 }}>Review calibration</p>
            <div style={panel}>
              <div style={{ fontSize: 12 }}>
                Ultron min / avg:{' '}
                <b>
                  {summary.minU != null ? summary.minU.toFixed(2) : 'n/a'} / {summary.avgU != null ? summary.avgU.toFixed(2) : 'n/a'}
                </b>
              </div>
              <div style={{ fontSize: 12, marginTop: 4 }}>
                Random talk max: <b>{noiseMax.toFixed(2)}</b>
                {noiseWord ? ` (“${noiseWord}”)` : ''} ({noiseHits} hits)
              </div>
              <div style={{ fontSize: 13, marginTop: 8 }}>
                New threshold: <b>{summary.suggested.toFixed(2)}</b>
              </div>
              {summary.overlap && (
                <div style={{ fontSize: 11, color: '#ffd080', marginTop: 6 }}>
                  Some random talk scored close to “Ultron”. You can still apply or retry closer to the mic.
                </div>
              )}
            </div>
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <button type="button" disabled={busy || ultronScores.length === 0} onClick={applyThreshold} style={btnPrimary}>
                Save threshold ({summary.suggested.toFixed(2)})
              </button>
              <button type="button" disabled={busy} onClick={startUltron} style={btnSecondary}>
                Retry
              </button>
            </div>
          </>
        )}
      </div>
    </div>
  );
}

const btnPrimary: CSSProperties = {
  padding: '8px 14px',
  borderRadius: 999,
  border: '1px solid rgba(255,110,110,0.65)',
  background: 'rgba(220,70,70,0.28)',
  color: '#fff',
  fontSize: 13,
  fontWeight: 600,
  cursor: 'pointer',
};

const btnSecondary: CSSProperties = {
  padding: '8px 14px',
  borderRadius: 999,
  border: '1px solid rgba(255,255,255,0.2)',
  background: 'rgba(255,255,255,0.06)',
  color: '#f5ecea',
  fontSize: 13,
  cursor: 'pointer',
};

const barTrack: CSSProperties = {
  height: 8,
  borderRadius: 999,
  background: 'rgba(255,255,255,0.1)',
  overflow: 'hidden',
};

const barFill: CSSProperties = {
  height: '100%',
  borderRadius: 999,
  background: 'linear-gradient(90deg, #ff6b6b, #ffa07a)',
  transition: 'width 0.25s ease',
};

const panel: CSSProperties = {
  borderRadius: 12,
  border: '1px solid rgba(255,255,255,0.12)',
  background: 'rgba(0,0,0,0.32)',
  padding: '10px 12px',
  display: 'flex',
  flexDirection: 'column',
  gap: 2,
};
