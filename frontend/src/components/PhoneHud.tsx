import { onBackButtonPress } from '@tauri-apps/api/app';
import '@fontsource-variable/geist';
import { useEffect, useRef, useState, type FormEvent, type ReactNode } from 'react';
import { ArrowUp, Camera, Crosshair, MessageSquareText, Mic, Orbit, PersonStanding, Settings2, Square, X } from 'lucide-react';
import { openKeyPage } from '../lib/brain';
import { allowPilot } from '../lib/pilot';
import type { WakeStatus } from '../lib/phone';

/**
 * The phone's face: one living core, one line of large text, one glass dock in thumb
 * reach. Everything else (chat, activity, the PC's vitals) waits in a bottom sheet.
 * Only the layout lives here: UltronPage keeps the brain, voice and state for PC and phone.
 */
type Phase = 'idle' | 'listening' | 'thinking' | 'speaking';
type Line = { role: 'user' | 'ultron' | 'system'; text: string };
export type Sheet = 'chat' | 'activity' | 'pc';

const IDEAS = ['Plan my day', 'What’s in the news today?', 'Explain something new to me'];

/** Android's back button closes the top layer (settings, sheet, camera) before leaving the app. */
export function useBack(open: boolean, closeTop: () => void) {
  const close = useRef(closeTop);
  close.current = closeTop;
  useEffect(() => {
    if (!open) return; // nothing to close: Android leaves the app as usual
    const listener = onBackButtonPress(() => close.current());
    return () => void listener.then((l) => l.unregister()).catch(() => undefined);
  }, [open]);
}

function greeting(name: string) {
  const h = new Date().getHours();
  return `Good ${h < 12 ? 'morning' : h < 18 ? 'afternoon' : 'evening'}${name ? `, ${name}` : ''}`;
}

export function PhoneHud(p: {
  phase: Phase;
  linked: boolean;
  local: boolean; // Gemma, on this phone, is answering
  log: Line[];
  heard: string;
  wakeEnabled: boolean;
  wakeStatus: WakeStatus | null;
  debugLogs?: boolean;
  wakeBridge?: string;
  wakePollCount?: number;
  tapDebug?: string;
  onBatteryOpt?: () => void;
  onExactAlarm?: () => void;
  callMe: string;
  look: 'orb' | 'humanoid';
  waking: boolean; // the humanoid is loading
  vision: boolean;
  pilot: boolean;
  pilotCard: 'old' | 'off' | 'ready' | null; // the pop-up at every switch-on
  onPilot: () => void;
  onPilotCard: (next: 'close' | 'start' | 'coffee') => void;
  draft: string;
  orb: ReactNode;
  activity: ReactNode;
  pc: ReactNode;
  sheet: Sheet | null;
  onSheet: (s: Sheet | null) => void;
  onLook: () => void;
  onVision: () => void;
  onSettings: () => void;
  onCore: () => void;
  onDraft: (s: string) => void;
  onAsk: (s: string) => void;
  onBriefing?: () => void;
  onExpenses?: () => void;
  timerRemainingSec?: number;
  onCancelTimer?: () => void;
}) {
  const { phase, log, wakeStatus } = p;
  const showDebug = !!p.debugLogs;
  const chatRef = useRef<HTMLDivElement>(null);
  const [talked, setTalked] = useState(false); // since opening: old history isn't a headline
  useEffect(() => {
    if (phase === 'thinking' || phase === 'speaking') setTalked(true); // an instant answer never thinks
  }, [phase]);
  useEffect(() => {
    if (p.sheet === 'chat') chatRef.current?.scrollTo({ top: chatRef.current.scrollHeight });
  }, [p.sheet, log]);

  const last = log[log.length - 1];
  const rawReply = [...log].reverse().find((l) => l.role === 'ultron' && l.text)?.text ?? '';
  const reply = rawReply;
  const asked = [...log].reverse().find((l) => l.role === 'user')?.text ?? '';
  const waiting = phase === 'thinking' && !(last?.role === 'ultron' && last.text);
  const head = p.heard || (waiting ? asked : talked && reply ? reply : p.vision ? '' : greeting(p.callMe));
  const size = head.length < 70 ? 'l' : head.length < 190 ? 'm' : 's';
  const state = { idle: 'Tap the core to talk', listening: 'Listening', thinking: p.local ? 'Thinking on this phone. The first answer takes the longest.' : 'Thinking', speaking: 'Speaking' }[phase];
  const busy = phase === 'thinking' || phase === 'speaking';
  const typed = !!p.draft.trim();
  const note = last?.role === 'system' ? last.text : p.waking ? 'The humanoid is loading. It needs the internet for that.' : '';

  const wakeState = !p.wakeEnabled
    ? 'off'
    : wakeStatus?.status === 'no_permission'
      ? 'no_permission'
      : wakeStatus?.status === 'speaking'
        ? 'speaking'
        : wakeStatus?.status === 'command'
          ? 'command'
          : wakeStatus?.status === 'listening'
            ? 'listening'
            : wakeStatus?.status === 'restarting'
              ? 'restarting'
              : wakeStatus?.status === 'paused' || busy
                ? 'paused'
                : wakeStatus?.status === 'error'
                  ? 'error'
                  : 'starting';
  const debugText = wakeStatus?.debugState || '';
  const stateTrace = wakeStatus?.stateTrace || '';
  const oneShotLog = wakeStatus?.oneShotLog || '';
  const rmsText = (wakeStatus?.rmsDb ?? 0).toFixed(1);
  const rmsCount = wakeStatus?.rmsCount ?? 0;
  const entryCount = wakeStatus?.entryCount ?? 0;
  const startCalledCount = wakeStatus?.startCalledCount ?? 0;
  const onMainThread = wakeStatus?.onMainThread ?? true;
  const readyFired = wakeStatus?.readyFired ?? false;
  const speechFired = wakeStatus?.speechFired ?? false;
  const blockedReason = wakeStatus?.blockedReason || '';
  const pollCount = p.wakePollCount ?? 0;
  const bridgeLine = p.wakeBridge || 'Bridge: waiting...';
  const restartCount = wakeStatus?.restartCount ?? 0;
  const langMode = wakeStatus?.langMode || 'vosk (offline)';
  const serviceState = wakeStatus?.running ? 'running' : 'stopped';
  const screenAtWake = wakeStatus?.screenAtWake || 'n/a';
  const wakeAlias = wakeStatus?.lastWakeAlias || '';
  const lastCompare = wakeStatus?.lastCompare || '';
  const wakeCount = wakeStatus?.wakeCount ?? 0;
  const wakeSensitivity = wakeStatus?.wakeSensitivity || 'medium';
  const activeThreshold = wakeStatus?.activeThreshold;
  const isCalibrated = (wakeStatus?.calibratedThreshold ?? -1) > 0;
  const thrBadge = activeThreshold != null ? `(${activeThreshold.toFixed(2)}${isCalibrated ? ' cal' : ''})` : '';
  const wakeScoreLog = wakeStatus?.wakeScoreLog || '';
  const aliasCount = wakeStatus?.aliasCount ?? 0;
  const ourGroupLoaded = wakeStatus?.ourGroupLoaded ?? false;
  const grammarEnabled = wakeStatus?.grammarEnabled ?? false;
  const aliasList = wakeStatus?.aliasList || '';
  const showBatteryBtn = wakeStatus != null && wakeStatus.ignoringBatteryOpt === false && !!p.onBatteryOpt;
  const exactAlarmGranted = wakeStatus?.exactAlarmGranted;
  const showExactAlarmBtn = wakeStatus != null && exactAlarmGranted === false && !!p.onExactAlarm;
  const reminderLog = wakeStatus?.reminderLog || '';
  const cleanStatusLabel =
    phase === 'speaking' || wakeState === 'speaking'
      ? 'Speaking'
      : phase === 'thinking'
        ? 'Thinking'
        : phase === 'listening' || wakeState === 'command' || wakeState === 'listening'
          ? 'Listening'
          : wakeState === 'off'
            ? 'Off'
            : wakeState === 'no_permission'
              ? 'No mic permission'
              : wakeState === 'paused'
                ? 'Paused'
                : wakeState === 'restarting'
                  ? 'Listening'
                  : 'Starting...';
  const wakeLabel = !showDebug
    ? cleanStatusLabel
    : wakeState === 'off'
      ? 'Wake word off'
      : debugText ||
        (wakeState === 'speaking'
          ? 'Speaking...'
          : wakeState === 'command'
            ? 'Listening...'
            : wakeState === 'listening'
              ? 'Listening for Ultron / Friday / Vision'
              : wakeState === 'paused'
                ? 'Paused'
                : wakeState === 'restarting'
                  ? 'Restarting...'
                  : 'Starting Vosk...');
  const livePartial = wakeStatus?.partialText || '';
  const lastHeardText = wakeStatus?.lastHeard || p.heard || '';
  const lastErrorText = wakeStatus?.lastError || '';

  const submit = (e: FormEvent) => {
    e.preventDefault();
    if (!typed) return;
    p.onAsk(p.draft.trim());
    p.onDraft('');
    (document.activeElement as HTMLElement | null)?.blur(); // keyboard away: the answer needs the room
  };

  return (
    <div className={`ph ${p.vision ? 'ph-seeing' : ''}`}>
      <style>{CSS}</style>
      <div className="ph-aura" aria-hidden />

      <header className="ph-top">
        <div className="ph-id">
          <b>ULTRON</b>
          <span className={p.linked ? 'on' : ''}>{p.linked ? 'Linked to your PC' : 'Standalone'}</span>
        </div>
        <button className="ph-ico" onClick={p.onLook} aria-label={p.look === 'orb' ? 'Show the humanoid' : 'Show the orb'}>
          {p.look === 'orb' ? <PersonStanding size={22} /> : <Orbit size={22} />}
        </button>
        <button className="ph-ico" onClick={() => p.onSheet('chat')} aria-label="Chat and activity">
          <MessageSquareText size={22} />
        </button>
        <button className="ph-ico" onClick={p.onSettings} aria-label="Settings">
          <Settings2 size={22} />
        </button>
      </header>

      <div className="ph-wake" role="status" aria-live="polite">
        <div className="ph-wake-row">
          <span className={`ph-wake-dot ph-dot-${wakeState}`} aria-hidden />
          <span className="ph-wake-text">{wakeLabel}</span>
        </div>
        {showDebug && p.wakeEnabled && (
          <>
            <p className="ph-wake-heard">
              service:{serviceState} · sens:{wakeSensitivity}{thrBadge} · grammar:{grammarEnabled ? 'ON' : 'OFF'} · screen:{screenAtWake} · wake:#{wakeCount}{wakeAlias ? `(${wakeAlias})` : ''} · {langMode}
            </p>
            <p className="ph-wake-heard">
              entry:#{entryCount} · start:#{startCalledCount}({onMainThread ? 'main' : 'bg!'}) · ready:{readyFired ? 'YES' : 'NO'} · speech:{speechFired ? 'YES' : 'NO'} · poll:#{pollCount} · #{restartCount}
            </p>
            <p className="ph-wake-heard">
              RMS: {rmsText} ({rmsCount}) · Blocked: {blockedReason || 'none'}
            </p>
            {stateTrace && <p className="ph-wake-heard">{stateTrace}</p>}
            {wakeScoreLog && <p className="ph-wake-heard">{wakeScoreLog}</p>}
            {oneShotLog && <p className="ph-wake-heard">{oneShotLog}</p>}
            {lastCompare && <p className="ph-wake-heard">{lastCompare}</p>}
            <p className="ph-wake-heard">{bridgeLine}</p>
            {aliasList && (
              <details style={{ marginTop: 4, fontSize: 10, opacity: 0.85, pointerEvents: 'auto' }}>
                <summary style={{ cursor: 'pointer' }}>
                  aliases:{aliasCount} · grammar:{grammarEnabled ? 'ON' : 'OFF'} · our group:{ourGroupLoaded ? 'YES' : 'NO'}
                </summary>
                <p className="ph-wake-heard" style={{ whiteSpace: 'normal', wordBreak: 'break-word' }}>{aliasList}</p>
              </details>
            )}
          </>
        )}
        {showDebug && wakeStatus != null && (
          <p className="ph-wake-heard">
            exactAlarm:{exactAlarmGranted ? 'YES' : 'NO'} · batteryOpt:{wakeStatus.ignoringBatteryOpt ? 'IGNORED' : 'ACTIVE'}
          </p>
        )}
        {(showExactAlarmBtn || showBatteryBtn) && (
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginTop: 6 }}>
            {showExactAlarmBtn && (
              <button
                type="button"
                onClick={p.onExactAlarm}
                style={{
                  padding: '5px 10px',
                  fontSize: 11,
                  borderRadius: 999,
                  border: '1px solid rgba(255,110,110,.55)',
                  background: 'rgba(255,80,80,.18)',
                  color: '#ffd0d0',
                  pointerEvents: 'auto',
                  cursor: 'pointer',
                }}
              >
                Allow exact alarms
              </button>
            )}
            {showBatteryBtn && (
              <button
                type="button"
                onClick={p.onBatteryOpt}
                style={{
                  padding: '5px 10px',
                  fontSize: 11,
                  borderRadius: 999,
                  border: '1px solid rgba(255,180,80,.45)',
                  background: 'rgba(255,160,50,.14)',
                  color: '#ffd699',
                  pointerEvents: 'auto',
                  cursor: 'pointer',
                }}
              >
                Disable battery optimization
              </button>
            )}
          </div>
        )}
        {showDebug && reminderLog && (
          <pre
            style={{
              margin: '6px 0 0',
              padding: '6px 8px',
              maxHeight: 110,
              overflowY: 'auto',
              borderRadius: 10,
              background: 'rgba(0,0,0,.38)',
              border: '1px solid rgba(255,255,255,.12)',
              color: '#e8dcd9',
              fontSize: 10,
              lineHeight: 1.35,
              whiteSpace: 'pre-wrap',
              wordBreak: 'break-word',
              pointerEvents: 'auto',
            }}
          >
            {reminderLog}
          </pre>
        )}
        {showDebug && p.tapDebug && <p className="ph-wake-heard">{p.tapDebug}</p>}
        {showDebug && livePartial && <p className="ph-wake-heard">Partial: “{livePartial}”</p>}
        {showDebug && lastHeardText && <p className="ph-wake-heard">Heard: “{lastHeardText}”</p>}
        {showDebug && lastErrorText && <p className="ph-wake-heard">Err: {lastErrorText}</p>}
      </div>

      <button className="ph-core" onClick={p.onCore} aria-label={phase === 'idle' ? 'Start talking' : phase === 'listening' ? 'Stop listening' : 'Interrupt'}>
        <svg viewBox="0 0 400 400" aria-hidden>
          <circle cx="200" cy="200" r="190" strokeWidth="6" strokeDasharray="1 8.95" />
          <circle cx="200" cy="200" r="176" strokeWidth="1.5" strokeDasharray="120 1000" className="arc" />
        </svg>
        {p.orb}
      </button>

      {(head || note) && (
        <section className="ph-say" aria-live="polite">
          <p className="ph-state">{state}</p>
          {head && <p className={`ph-head ph-${size} ${waiting ? 'ph-wait' : ''}`}>{head}</p>}
          {note && <p className="ph-note" role="status">{note}</p>}
        </section>
      )}

      {!p.vision && (p.timerRemainingSec ?? 0) > 0 && (() => {
        const total = Math.max(0, Math.floor(p.timerRemainingSec ?? 0));
        const h = Math.floor(total / 3600);
        const m = Math.floor((total % 3600) / 60);
        const s = total % 60;
        const label = h > 0
          ? `${h}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`
          : `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
        return (
          <div
            role="timer"
            aria-live="off"
            style={{
              display: 'inline-flex',
              alignItems: 'center',
              gap: 10,
              padding: '6px 14px',
              borderRadius: 999,
              background: 'rgba(108, 92, 231, 0.28)',
              border: '1px solid rgba(162, 155, 254, 0.55)',
              color: '#f2efff',
              fontSize: 15,
              fontWeight: 700,
              margin: '0 auto 8px',
            }}
          >
            <span>⏱ {label}</span>
            {p.onCancelTimer && (
              <button
                type="button"
                onClick={p.onCancelTimer}
                aria-label="Cancel timer"
                style={{
                  border: 'none',
                  background: 'rgba(255,255,255,0.16)',
                  color: '#fff',
                  borderRadius: 999,
                  padding: '2px 8px',
                  fontSize: 11,
                  cursor: 'pointer',
                }}
              >
                Cancel
              </button>
            )}
          </div>
        );
      })()}

      {!p.vision && (p.onBriefing || p.onExpenses) && (
        <div className="ph-home-actions">
          {p.onBriefing && (
            <button type="button" onClick={p.onBriefing}>
              Good Morning Briefing
            </button>
          )}
          {p.onExpenses && (
            <button type="button" onClick={p.onExpenses}>
              Expense Tracker
            </button>
          )}
        </div>
      )}

      {!talked && !p.vision && (
        <div className="ph-ideas">
          <button onClick={p.onVision}><Camera size={16} aria-hidden /> Ask about what you see</button>
          <button onClick={p.onPilot}><Crosshair size={16} aria-hidden /> Pilot: I use your phone for you</button>
          {IDEAS.map((i) => <button key={i} onClick={() => p.onAsk(i)}>{i}</button>)}
        </div>
      )}

      <form className={`ph-dock ph-dock-${phase}`} onSubmit={submit}>
        <button type="button" className={`ph-ico ${p.vision ? 'on' : ''}`} onClick={p.onVision} aria-pressed={p.vision} aria-label={p.vision ? 'Close the camera' : 'Open the camera'}>
          <Camera size={22} />
        </button>
        <button type="button" className={`ph-ico ${p.pilot ? 'on' : ''}`} onClick={p.onPilot} aria-pressed={p.pilot} aria-label={p.pilot ? 'Switch Pilot off' : 'Switch Pilot on'}>
          <Crosshair size={22} />
        </button>
        <label className="sr-only" htmlFor="ph-input">Message Ultron</label>
        <input id="ph-input" value={p.draft} onChange={(e) => p.onDraft(e.target.value)} placeholder={p.pilot ? 'What should I do?' : p.vision ? 'Ask about this' : 'Ask Ultron'} autoComplete="off" enterKeyHint="send" />
        {typed ? (
          <button type="submit" className="ph-go" aria-label="Send"><ArrowUp size={24} /></button>
        ) : (
          <button type="button" className="ph-go" onClick={p.onCore} aria-label={busy ? 'Stop' : phase === 'listening' ? 'Stop listening' : 'Talk'}>
            {busy ? <Square size={18} fill="currentColor" /> : phase === 'listening' ? <span className="ph-bars" aria-hidden><i /><i /><i /><i /></span> : <Mic size={24} />}
          </button>
        )}
      </form>

      {p.sheet && (
        <div className="ph-scrim" onClick={() => p.onSheet(null)}>
          <section className="ph-sheet" role="dialog" aria-label="Chat and activity" onClick={(e) => e.stopPropagation()}>
            <header>
              <div className="ph-tabs" role="tablist">
                {(['chat', 'activity', 'pc'] as const).map((t) => (
                  <button key={t} role="tab" aria-selected={p.sheet === t} onClick={() => p.onSheet(t)}>
                    {{ chat: 'Chat', activity: 'Activity', pc: 'My PC' }[t]}
                  </button>
                ))}
              </div>
              <button className="ph-ico" onClick={() => p.onSheet(null)} aria-label="Close"><X size={22} /></button>
            </header>
            <div className="ph-body" ref={chatRef} role="tabpanel">
              {p.sheet === 'chat' &&
                (log.length ? (
                  log.map((l, i) => (
                    <p key={i} className={`ph-msg ph-${l.role}`}>
                      {l.text || '···'}
                    </p>
                  ))
                ) : (
                  <p className="ph-empty">Your chats with Ultron show up here.</p>
                ))}
              {p.sheet === 'activity' && p.activity}
              {p.sheet === 'pc' && p.pc}
            </div>
          </section>
        </div>
      )}

      {p.pilotCard && (
        <div className="ph-scrim" onClick={() => p.onPilotCard('close')}>
          <section className="ph-sheet ph-pilot" role="dialog" aria-label="Pilot" onClick={(e) => e.stopPropagation()}>
            <header>
              <h2>Pilot is a premium feature. You get it free.</h2>
              <button className="ph-ico" onClick={() => p.onPilotCard('close')} aria-label="Close"><X size={22} /></button>
            </header>
            <p>One person builds this. If it helps you, please give something back: a star costs nothing, a chai is ₹50, a coffee ₹200.</p>
            <div className="ph-give">
              <button onClick={() => void openKeyPage('star')}>⭐ Give a star</button>
              <button onClick={() => p.onPilotCard('coffee')}>☕ Chai or coffee</button>
            </div>
            {p.pilotCard === 'old' ? (
              <p>Pilot needs Android 11 or newer.</p>
            ) : p.pilotCard === 'off' ? (
              <>
                <p>First, allow it once: in Android’s Accessibility settings, open <b>Ultron Pilot</b> and switch it on. Then tap Pilot here again.</p>
                <p className="ph-fine">Is it greyed out? Open Ultron’s App info in Android settings, tap the three dots, then “Allow restricted settings”.</p>
                <button className="ph-start" onClick={() => (p.onPilotCard('close'), void allowPilot())}>Open Android settings</button>
              </>
            ) : (
              <>
                <p className="ph-fine">Pilot sends the words on your screen to the AI you chose. It asks before it sends, buys or deletes, never types passwords, and stays out of banking apps. Stop it with STOP.</p>
                <button className="ph-start" onClick={() => p.onPilotCard('start')}>Start Pilot</button>
              </>
            )}
          </section>
        </div>
      )}
    </div>
  );
}

const CSS = `
.jv-phone{--text:#fff3f0;--muted:#cdaea9;--glass:rgba(34,12,12,.62);--edge:rgba(255,255,255,.13);--warm:#ff9a5a;--spring:cubic-bezier(.2,.9,.25,1.15);
  background:#050102;font-family:"Geist Variable",Roboto,system-ui,sans-serif;-webkit-tap-highlight-color:transparent}
.jv-phone .jv-splash .jv-brand{font:300 30px/1 "Geist Variable",sans-serif;letter-spacing:.34em;margin-right:-.34em}
.jv-phone .jv-splash .jv-sub{font-family:"Geist Variable",sans-serif}
.jv-phone button:active{opacity:.65}
.jv-phone .jv-grid{display:none}
.ph{position:absolute;inset:0;z-index:1;display:flex;flex-direction:column;
  padding:max(env(safe-area-inset-top),36px) 0 calc(66px + max(env(safe-area-inset-bottom),12px))}
.ph>*{position:relative}
.ph-aura{position:absolute!important;inset:0;z-index:-1;pointer-events:none;overflow:hidden;transition:opacity .8s;opacity:.55}
.ph-aura::before,.ph-aura::after{content:"";position:absolute;width:130vw;height:62vh;left:-15vw;bottom:-34vh;border-radius:50%;will-change:transform;
  background:radial-gradient(closest-side,color-mix(in srgb,var(--acc) 62%,transparent),transparent);animation:ph-drift 13s ease-in-out infinite alternate}
.ph-aura::after{width:90vw;height:44vh;left:35vw;bottom:-26vh;background:radial-gradient(closest-side,color-mix(in srgb,var(--warm) 42%,transparent),transparent);animation:ph-drift 9s ease-in-out infinite alternate-reverse}
.jv-listening .ph-aura,.jv-speaking .ph-aura{opacity:1}
.jv-thinking .ph-aura{opacity:.85}
.jv-thinking .ph-aura::before,.jv-thinking .ph-aura::after{animation-duration:2.4s}
@keyframes ph-drift{from{transform:translate3d(-7%,4%,0) scale(1)}to{transform:translate3d(9%,-7%,0) scale(1.12)}}
.jv-look-humanoid .ph-aura{opacity:.35}
.ph-top{display:flex;align-items:center;gap:8px;padding:8px 12px 8px 22px}
.ph-id{flex:1;min-width:0}
.ph-id b{display:block;font-weight:500;font-size:15px;letter-spacing:.26em}
.ph-id span{display:flex;align-items:center;gap:7px;margin-top:3px;font-size:13px;color:var(--muted)}
.ph-id span::before{content:"";width:7px;height:7px;border-radius:50%;border:1.5px solid var(--muted)}
.ph-id span.on::before{border-color:#4be08a;background:#4be08a}
.ph-ico{flex:none;display:grid;place-items:center;width:48px;height:48px;padding:0;border:0;border-radius:50%;background:none;color:var(--text);transition:background .2s,opacity .12s}
.ph-ico.on{background:var(--text);color:#1a0505}
.ph-wake{flex:none;margin:2px 16px 0;padding:8px 14px;border-radius:16px;background:var(--glass);border:1px solid var(--edge);backdrop-filter:blur(16px)}
.ph-wake-row{display:flex;align-items:center;gap:8px;min-width:0}
.ph-wake-dot{flex:none;width:9px;height:9px;border-radius:50%;background:#8f7a76}
.ph-dot-listening{background:#4be08a;box-shadow:0 0 10px rgba(75,224,138,.75);animation:ph-pulse 1.4s ease-in-out infinite}
.ph-dot-command{background:#4be08a;box-shadow:0 0 12px rgba(75,224,138,.9);animation:ph-pulse .9s ease-in-out infinite}
.ph-dot-speaking{background:#7db8ff;box-shadow:0 0 12px rgba(125,184,255,.9);animation:ph-pulse 1.1s ease-in-out infinite}
.ph-dot-restarting{background:#ffb84d;box-shadow:0 0 10px rgba(255,184,77,.8)}
.ph-dot-paused{background:#ffb84d}
.ph-dot-starting{background:#7db8ff}
.ph-dot-no_permission,.ph-dot-error{background:#ff5a5a}
.ph-dot-off{background:#6f5f5c}
@keyframes ph-pulse{0%,100%{opacity:1;transform:scale(1)}50%{opacity:.45;transform:scale(.82)}}
.ph-wake-text{font-size:13px;font-weight:500;color:var(--text);overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.ph-wake-heard{margin:4px 0 0;font-size:12px;line-height:1.35;color:var(--muted);display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden;overflow-wrap:anywhere}
.ph-seeing .ph-wake{margin-bottom:8px}
.ph-core{align-self:center;flex:0 1 auto;display:block;width:min(100vw,50dvh);aspect-ratio:1;min-height:0;margin:auto 0 0;padding:0;border:0;background:none;border-radius:50%}
.ph-core .jv-canvas{position:absolute;inset:0;width:100%;height:100%}
/* no taps: as it turns, the ring's square corners reach over the top buttons */
.ph-core svg{pointer-events:none;position:absolute;inset:3%;width:94%;height:94%;fill:none;stroke:var(--acc);opacity:.34;animation:jv-rot 90s linear infinite;transition:opacity .5s}
.ph-core svg .arc{opacity:0;transition:opacity .4s;transform-origin:center;stroke:var(--warm);stroke-linecap:round}
.jv-thinking .ph-core svg{opacity:.8}
.jv-thinking .ph-core svg .arc{opacity:1;animation:jv-rot 1.3s linear infinite}
.jv-look-humanoid .ph-core{opacity:0;flex:1 1 auto;height:0}
.jv-look-humanoid .ph::after{content:"";position:absolute;inset:auto 0 0;height:52%;z-index:-1;background:linear-gradient(transparent,rgba(5,1,2,.92) 62%);pointer-events:none}
.ph-say{flex:0 1 auto;min-height:0;display:flex;flex-direction:column;align-items:center;padding:4px 26px 18px;margin-bottom:auto;text-align:center}
.jv-look-humanoid .ph-say{margin-bottom:0}
.ph-state{margin:0 0 10px;font-size:14px;color:var(--muted)}
.jv-listening .ph-state,.jv-speaking .ph-state{color:color-mix(in srgb,var(--acc) 45%,#fff)}
.ph-head{margin:0;max-width:34ch;min-height:0;overflow-y:auto;overflow-wrap:anywhere;text-wrap:balance;font-weight:300;letter-spacing:-.02em;color:var(--text);scrollbar-width:none;animation:ph-up .5s var(--spring)}
.ph-l{font-size:33px;line-height:1.16}.ph-m{font-size:23px;line-height:1.32;letter-spacing:-.01em}.ph-s{max-height:30dvh;font-size:18px;line-height:1.45;font-weight:400;letter-spacing:0;text-wrap:pretty}
.ph-wait{background:linear-gradient(100deg,rgba(255,243,240,.62) 35%,#fff 50%,rgba(255,243,240,.62) 65%) 0/260% 100%;-webkit-background-clip:text;background-clip:text;color:transparent;animation:ph-shine 1.7s linear infinite}
@keyframes ph-shine{from{background-position:130% 0}to{background-position:-30% 0}}
@keyframes ph-up{from{opacity:0;transform:translateY(14px)}}
.ph-note{margin:14px 0 0;padding:10px 16px;border-radius:16px;background:var(--glass);font-size:14px;line-height:1.45;color:var(--text)}
.ph-home-actions{flex:none;display:flex;gap:8px;justify-content:center;padding:0 16px 10px}
.ph-home-actions button{flex:1;max-width:210px;height:42px;padding:0 14px;border:1px solid color-mix(in srgb,var(--acc) 38%,var(--edge));border-radius:21px;background:color-mix(in srgb,var(--glass) 88%,var(--acc) 12%);color:var(--text);font:500 13px "Geist Variable",sans-serif;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.ph-ideas{flex:none;display:flex;gap:8px;overflow-x:auto;padding:0 16px 14px;scrollbar-width:none;scroll-snap-type:x proximity;scroll-padding:16px}
.ph-ideas button,.pv-asks button{flex:none;display:inline-flex;align-items:center;gap:8px;height:48px;padding:0 18px;border:1px solid var(--edge);border-radius:24px;background:var(--glass);color:var(--text);font:400 15px "Geist Variable",sans-serif;scroll-snap-align:start}
.ph-dock{flex:none;display:flex;align-items:center;gap:4px;margin:0 14px 6px;padding:7px;border-radius:36px;background:var(--glass);backdrop-filter:blur(22px) saturate(1.5);box-shadow:inset 0 1px 0 rgba(255,255,255,.16),inset 0 0 0 1px var(--edge),0 12px 40px rgba(0,0,0,.5)}
.ph-dock::before{content:"";position:absolute;inset:-14px 6%;z-index:-1;border-radius:50px;background:linear-gradient(90deg,var(--acc),var(--warm),var(--acc)) 0/200% 100%;filter:blur(24px);opacity:.16;transition:opacity .5s;animation:ph-flow 5s linear infinite}
.ph-dock-listening::before,.ph-dock-speaking::before{opacity:.45}
.ph-dock-thinking::before{opacity:.5;animation-duration:1.4s}
@keyframes ph-flow{to{background-position:200% 0}}
.ph-dock input{flex:1;min-width:0;height:56px;padding:0 6px;border:0;background:none;color:var(--text);font:400 17px "Geist Variable",sans-serif}
.ph-dock input:focus-visible{outline:none!important}
.ph-dock:focus-within{box-shadow:inset 0 0 0 1.5px color-mix(in srgb,var(--acc) 70%,#fff),0 12px 40px rgba(0,0,0,.5)}
.ph-dock input::placeholder{color:var(--muted);opacity:1}
.ph-go{flex:none;display:grid;place-items:center;width:56px;height:56px;padding:0;border:0;border-radius:50%;color:#fff;background:linear-gradient(150deg,color-mix(in srgb,var(--acc) 78%,var(--warm)),color-mix(in srgb,var(--acc) 72%,#000));box-shadow:inset 0 1px 1px rgba(255,255,255,.4);transition:border-radius .35s var(--spring)}
.ph-dock-thinking .ph-go,.ph-dock-speaking .ph-go{border-radius:19px}
.ph-bars{display:flex;align-items:center;gap:4px;height:24px}
.ph-bars i{width:4px;height:100%;border-radius:2px;background:#fff;transform:scaleY(.3);animation:ph-bar .8s ease-in-out infinite alternate}
.ph-bars i:nth-child(2){animation-delay:-.5s}.ph-bars i:nth-child(3){animation-delay:-.2s}.ph-bars i:nth-child(4){animation-delay:-.7s}
@keyframes ph-bar{to{transform:scaleY(1)}}
.ph-scrim{position:absolute!important;inset:0;z-index:5;display:flex;align-items:flex-end;background:rgba(0,0,0,.6);animation:jv-fade .2s}
.ph-sheet{display:flex;flex-direction:column;width:100%;height:78dvh;border-radius:32px 32px 0 0;background:#170808;box-shadow:inset 0 1px 0 rgba(255,255,255,.14);animation:ph-rise .42s cubic-bezier(.2,.9,.25,1)}
@keyframes ph-rise{from{transform:translateY(100%)}}
.ph-sheet>header{display:flex;align-items:center;justify-content:space-between;padding:14px 12px 10px 16px}
.ph-tabs{display:flex;padding:4px;border-radius:28px;background:rgba(255,255,255,.07)}
.ph-tabs button{min-height:48px;padding:0 17px;border:0;border-radius:24px;background:none;color:var(--muted);font:500 15px "Geist Variable",sans-serif;transition:background .25s,color .25s}
.ph-tabs button[aria-selected=true],.ph-tabs button[aria-pressed=true]{background:var(--text);color:#1a0505}
.ph-body{flex:1;min-height:0;overflow-y:auto;overscroll-behavior:contain;display:flex;flex-direction:column;gap:10px;padding:8px 18px max(env(safe-area-inset-bottom),24px)}
.ph-msg{flex:none;margin:0;max-width:86%;font-size:16px;line-height:1.5;overflow-wrap:anywhere}
.ph-msg.ph-user{align-self:flex-end;padding:11px 16px;border-radius:22px 22px 6px 22px;background:color-mix(in srgb,var(--acc) 34%,#1c0808)}
.ph-msg.ph-ultron{align-self:flex-start;padding:4px 0}
.ph-msg.ph-system{align-self:center;text-align:center;font-size:14px;color:var(--muted)}
.ph-pilot{height:auto;max-height:86dvh;overflow-y:auto;gap:14px;padding-bottom:max(env(safe-area-inset-bottom),24px)}
.ph-pilot h2{margin:0;font:500 21px/1.3 "Geist Variable",sans-serif}
.ph-pilot p{margin:0;padding:0 16px;font-size:16px;line-height:1.5}.ph-pilot .ph-fine{font-size:14px;color:var(--muted)}
.ph-give{display:flex;gap:8px;padding:0 16px}
.ph-give button{flex:1;height:48px;border:1px solid var(--edge);border-radius:24px;background:var(--glass);color:var(--text);font:500 15px "Geist Variable",sans-serif}
.ph-start{height:54px;margin:0 16px;border:0;border-radius:27px;background:var(--text);color:#1a0505;font:600 17px "Geist Variable",sans-serif}
.ph-empty{margin:auto;max-width:28ch;text-align:center;font-size:16px;line-height:1.5;color:var(--muted)}
.ph-body .jv-feed{max-height:none;gap:16px}
.ph-body .jv-feed b,.ph-body .jv-feed time,.ph-body .jv-meter span,.ph-body .jv-meter b,.ph-body dt{font-family:"Geist Variable",sans-serif;font-size:14px;letter-spacing:0;text-transform:none}
.ph-body .jv-feed b{color:var(--text)}.ph-body .jv-feed span{font-size:14px}
.ph-body .jv-meters{grid-template-columns:1fr;gap:18px}
.ph-body dl{display:grid;grid-template-columns:auto 1fr;gap:12px;margin:10px 0 0;font-size:15px}
.ph-body dt{color:var(--muted)}.ph-body dd{margin:0;text-align:right;overflow-wrap:anywhere}
.ph-seeing .ph-core,.ph-seeing .ph-aura,.ph-seeing .ph-top{display:none}
.ph-seeing{pointer-events:none;justify-content:flex-end}.ph-seeing>*{pointer-events:auto}
.ph-seeing .ph-say{margin:0 14px 78px;padding:16px 20px;border-radius:26px;background:rgba(14,4,4,.78);text-align:left;align-items:flex-start}
.ph-seeing .ph-head{max-width:none;font-size:18px;line-height:1.42;font-weight:400;letter-spacing:0;max-height:30dvh;text-wrap:pretty}
.ph-seeing .ph-note{margin:0;padding:0;background:none}
.jv-phone .jv-drawer{width:100%;border:0;background:#0d0404;gap:22px;padding:max(env(safe-area-inset-top),36px) 20px calc(76px + max(env(safe-area-inset-bottom),16px))}
.jv-phone .jv-drawer h2{font:400 28px/1 "Geist Variable",sans-serif;letter-spacing:-.02em;text-transform:none;color:var(--text)}
.jv-phone .jv-drawer label,.jv-phone .jv-drawer fieldset{font-size:15px}
.jv-phone .jv-drawer legend{font-size:18px;font-weight:500;color:var(--text);margin-bottom:12px}
.jv-phone .jv-drawer select,.jv-phone .jv-drawer label>input:not([type]),.jv-phone .jv-drawer label>input[type=password]{width:100%;min-width:0;height:52px;padding:0 14px;border:1px solid var(--edge);border-radius:16px;background:#1d0b0b;color:var(--text);font:400 16px "Geist Variable",sans-serif}
.jv-phone .jv-drawer .jv-icon{width:48px;height:48px;border-radius:50%;border:0;background:rgba(255,255,255,.08)}
.jv-phone .jv-drawer .jv-reset{height:52px;border-radius:26px;border-color:var(--edge);color:var(--text);font:500 15px "Geist Variable",sans-serif}
.jv-phone .pl-mode button{flex:1}
.jv-phone .jv-drawer .jv-go{display:flex;align-items:center;justify-content:center;gap:10px}
.jv-phone .jv-drawer details{display:flex;flex-direction:column;gap:14px;border-top:1px solid var(--edge)}
.jv-phone .jv-drawer details>*{margin-bottom:14px}.jv-phone .jv-drawer details .jv-reset{width:100%}
.jv-phone .jv-drawer summary{min-height:48px;display:flex;align-items:center;margin:0;color:var(--text)}
.jv-phone .jv-drawer summary::after{content:"+";margin-left:auto;font-size:24px;font-weight:300;color:var(--muted)}.jv-phone .jv-drawer details[open]>summary::after{content:"–"}
.jv-phone .jv-drawer .jv-hint{font-size:15px;line-height:1.45}
.jv-phone .jv-swatches{justify-content:space-between;gap:4px}
.ph-ideas::-webkit-scrollbar,.ph-head::-webkit-scrollbar,.pv-asks::-webkit-scrollbar{display:none}
@media (max-height:640px){.ph-ideas{display:none}.ph-l{font-size:24px}} /* the keyboard is open */
@media (orientation:landscape) and (max-height:520px){.ph-core{width:min(38vw,42dvh)}.ph-ideas{display:none}.ph-l{font-size:24px}}
@media (prefers-reduced-motion:reduce){.ph *,.ph *::before,.ph *::after{animation:none!important}.ph-wait{background:none;color:var(--text)}}
`;
