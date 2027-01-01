import { useEffect, useState } from 'react';
import {
  cancelPendingReminder,
  getBriefingConfig,
  getExpenseRates,
  getNotifReaderStatus,
  getOfflineAlarmStatus,
  getOverlayStatus,
  listPendingReminders,
  openAppInfoSettings,
  openNotifReaderSettings,
  requestOverlayPermission,
  saveBriefingConfig,
  saveNotifReaderConfig,
  setExpenseRates,
  type BriefingConfig,
  type ExpenseRateItem,
  type NotifReaderConfig,
  type OfflineAlarmStatus,
  type PendingReminderItem,
} from '../lib/phone';

type Props = {
  onRunBriefing: () => void;
  onOpenExpenses: () => void;
  section?: 'all' | 'alarms' | 'briefing' | 'notif';
  onSummary?: (s: {
    reminderCount: number;
    city: string;
    earningsTarget: number;
    notifGranted: boolean;
    notifEnabled: boolean;
  }) => void;
};

export function PhoneExtrasSettings({ onRunBriefing, onOpenExpenses, section = 'all', onSummary }: Props) {
  const [brief, setBrief] = useState<BriefingConfig>({
    city: 'Kochi',
    earningsTarget: 1500,
    includeWeather: true,
    includeReminders: true,
    includeEarnings: true,
    includeNews: true,
  });
  const [briefMsg, setBriefMsg] = useState('');
  const [rates, setRates] = useState<ExpenseRateItem[]>([
    { key: 'chaya', name: 'Chaya', rate: 12 },
    { key: 'cigarette', name: 'Cigarette', rate: 13 },
    { key: 'cold boost', name: 'Cold Boost', rate: 50 },
  ]);
  const [newRateName, setNewRateName] = useState('');
  const [newRateVal, setNewRateVal] = useState('');
  const [rateMsg, setRateMsg] = useState('');
  const [overlayGranted, setOverlayGranted] = useState(false);
  const [reminders, setReminders] = useState<PendingReminderItem[]>([]);
  const [offlineStatus, setOfflineStatus] = useState<OfflineAlarmStatus | null>(null);
  const [offlineChecking, setOfflineChecking] = useState(false);
  const [notif, setNotif] = useState<NotifReaderConfig>({
    permissionGranted: false,
    enabled: false,
    readWhatsApp: true,
    readCalls: true,
    readSms: false,
    muteDuringCall: true,
  });

  const emitSummary = (
    b: BriefingConfig,
    rList: PendingReminderItem[],
    n: NotifReaderConfig,
  ) => {
    onSummary?.({
      reminderCount: rList.length,
      city: b.city || 'Kochi',
      earningsTarget: b.earningsTarget || 0,
      notifGranted: !!n.permissionGranted,
      notifEnabled: !!n.enabled,
    });
  };

  const checkOfflineVoice = () => {
    setOfflineChecking(true);
    void getOfflineAlarmStatus()
      .then(setOfflineStatus)
      .finally(() => setOfflineChecking(false));
  };

  const refreshPerms = () => {
    void Promise.all([getNotifReaderStatus(), getOverlayStatus(), listPendingReminders()]).then(
      ([n, ov, rList]) => {
        setNotif(n);
        setOverlayGranted(!!ov.granted);
        setReminders(rList);
        emitSummary(brief, rList, n);
      },
    );
    checkOfflineVoice();
  };

  useEffect(() => {
    void getBriefingConfig().then((b) => {
      setBrief(b);
      emitSummary(b, reminders, notif);
    });
    void getExpenseRates().then(setRates);
    refreshPerms();
    const onFocus = () => refreshPerms();
    const onVis = () => {
      if (document.visibilityState === 'visible') refreshPerms();
    };
    window.addEventListener('focus', onFocus);
    document.addEventListener('visibilitychange', onVis);
    return () => {
      window.removeEventListener('focus', onFocus);
      document.removeEventListener('visibilitychange', onVis);
    };
  }, []);

  const persistRates = async (next: ExpenseRateItem[]) => {
    setRates(next);
    const saved = await setExpenseRates(next);
    setRates(saved);
    setRateMsg('Item rates saved (future saves only).');
    window.setTimeout(() => setRateMsg(''), 2200);
  };

  const handleAddRate = async () => {
    const nm = newRateName.trim();
    const val = Number(newRateVal);
    if (!nm || !Number.isFinite(val) || val < 0) return;
    const key = nm.toLowerCase();
    const existsIdx = rates.findIndex((r) => r.key === key || r.name.toLowerCase() === key);
    const next =
      existsIdx >= 0
        ? rates.map((r, i) => (i === existsIdx ? { ...r, name: nm, rate: val } : r))
        : [...rates, { key, name: nm, rate: val }];
    setNewRateName('');
    setNewRateVal('');
    await persistRates(next);
  };

  const saveBrief = async (next: BriefingConfig) => {
    setBrief(next);
    await saveBriefingConfig(next);
    emitSummary(next, reminders, notif);
    setBriefMsg('Briefing settings saved.');
    window.setTimeout(() => setBriefMsg(''), 2000);
  };

  const saveNotif = async (patch: Partial<Omit<NotifReaderConfig, 'permissionGranted' | 'perApp'>>) => {
    const next = { ...notif, ...patch };
    setNotif(next);
    const updated = await saveNotifReaderConfig({
      enabled: next.enabled,
      readWhatsApp: next.readWhatsApp,
      readCalls: next.readCalls,
      readSms: next.readSms,
      muteDuringCall: next.muteDuringCall,
    });
    setNotif(updated);
    emitSummary(brief, reminders, updated);
  };

  const showAlarms = section === 'all' || section === 'alarms';
  const showBriefing = section === 'all' || section === 'briefing';
  const showNotif = section === 'all' || section === 'notif';

  return (
    <>
      {showAlarms && (
      <fieldset>
        <legend>Alarms &amp; Reminders ({reminders.length})</legend>
        <div
          style={{
            padding: '8px 10px',
            borderRadius: 12,
            background: 'rgba(255,255,255,0.05)',
            marginBottom: 8,
            fontSize: 12,
            lineHeight: 1.5,
          }}
        >
          <div>
            Offline alarm voice:{' '}
            <b style={{ color: offlineStatus?.ready ? '#9ef0b0' : '#ffb8a0' }}>
              {offlineChecking ? 'Checking...' : offlineStatus?.ready ? 'Ready (English)' : 'Not ready'}
            </b>
          </div>
          <div>
            Offline Malayalam TTS:{' '}
            <b style={{ color: offlineStatus?.ttsMlOfflineReady ? '#9ef0b0' : '#ffb8a0' }}>
              {offlineChecking
                ? 'Checking...'
                : offlineStatus?.ttsMlOfflineReady
                  ? `Ready${offlineStatus.ttsMlVoiceName ? ` (${offlineStatus.ttsMlVoiceName})` : ''}`
                  : 'Not ready'}
            </b>
          </div>
          {offlineStatus && (
            <details style={{ marginTop: 8 }}>
              <summary style={{ fontSize: 13 }}>Logs</summary>
              <div style={{ fontSize: 11, opacity: 0.78 }}>
                SDK {offlineStatus.androidSdk || '?'} · On-device: {offlineStatus.onDeviceAvailable ? 'yes' : 'no'} · Lang:{' '}
                {offlineStatus.activeLang || 'en-IN'} (en-IN: {offlineStatus.hasEnInInstalled ? 'yes' : 'no'}, en-US:{' '}
                {offlineStatus.hasEnUsInstalled ? 'yes' : 'no'})
                {offlineStatus.installedLanguages.length > 0 && ` · [${offlineStatus.installedLanguages.join(', ')}]`}
                {offlineStatus.error && (
                  <div style={{ color: '#ffb8a0', marginTop: 2 }}>Debug: {offlineStatus.error}</div>
                )}
                {offlineStatus.lastRecognizerError && (
                  <div style={{ color: '#ffd180', marginTop: 2 }}>Last alarm err: {offlineStatus.lastRecognizerError}</div>
                )}
                {offlineStatus.recentLog && (
                  <pre
                    style={{
                      margin: '6px 0 0',
                      padding: '6px 8px',
                      borderRadius: 8,
                      background: 'rgba(0,0,0,0.32)',
                      fontSize: 10,
                      lineHeight: 1.4,
                      whiteSpace: 'pre-wrap',
                      wordBreak: 'break-word',
                      maxHeight: 160,
                      overflowY: 'auto',
                    }}
                  >
                    {offlineStatus.recentLog}
                  </pre>
                )}
              </div>
            </details>
          )}
          <div style={{ marginTop: 6 }}>
            <button type="button" className="jv-reset" style={{ height: 32, padding: '0 10px', fontSize: 12 }} onClick={checkOfflineVoice} disabled={offlineChecking}>
              Check offline voice
            </button>
          </div>
        </div>
        {reminders.length === 0 ? (
          <p className="jv-hint">ഇന്ന് റിമൈൻഡറുകൾ ഒന്നുമില്ല.</p>
        ) : (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
            {reminders.map((r) => {
              const todayStr = new Date().toLocaleDateString('en-US', { day: '2-digit', month: 'short' });
              const isToday = r.dateTime.toLowerCase().includes('today') || r.dateTime.toLowerCase().includes(todayStr.toLowerCase());
              let startX = 0;
              return (
                <div
                  key={r.id}
                  onTouchStart={(e) => {
                    startX = e.touches[0]?.clientX ?? 0;
                  }}
                  onTouchEnd={(e) => {
                    const endX = e.changedTouches[0]?.clientX ?? startX;
                    if (startX - endX > 70) {
                      void cancelPendingReminder(r.id).then(() =>
                        void listPendingReminders().then((rList) => {
                          setReminders(rList);
                          emitSummary(brief, rList, notif);
                        }),
                      );
                    }
                  }}
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: 8,
                    padding: '8px 10px',
                    borderRadius: 12,
                    background: r.mode === 'wakeup' ? 'rgba(255,90,70,0.16)' : 'rgba(255,255,255,0.06)',
                  }}
                >
                  <div style={{ minWidth: 0, flex: 1 }}>
                    <div style={{ fontSize: 13, fontWeight: 600 }}>
                      {r.mode === 'wakeup' ? '⏰ [Alarm] ' : '🔔 '}
                      {r.task}
                      {isToday && (
                        <span style={{ marginLeft: 6, fontSize: 10, padding: '1px 6px', borderRadius: 99, background: 'rgba(0,188,212,0.22)', color: '#9ff2ff' }}>
                          Today
                        </span>
                      )}
                    </div>
                    <div style={{ fontSize: 11, opacity: 0.78 }}>{r.dateTime} · swipe left or tap Delete</div>
                  </div>
                  <button
                    type="button"
                    className="jv-reset"
                    style={{ height: 34, padding: '0 12px', fontSize: 12 }}
                    onClick={() => {
                      void cancelPendingReminder(r.id).then(() =>
                        void listPendingReminders().then((rList) => {
                          setReminders(rList);
                          emitSummary(brief, rList, notif);
                        }),
                      );
                    }}
                  >
                    Delete
                  </button>
                </div>
              );
            })}
          </div>
        )}
      </fieldset>
      )}

      {showBriefing && (
      <fieldset>
        {section === 'all' && <legend>Daily Briefing &amp; Expenses</legend>}
        <label>
          Briefing city
          <input
            value={brief.city}
            onChange={(e) => setBrief({ ...brief, city: e.target.value })}
            onBlur={() => void saveBrief(brief)}
            placeholder="Kochi"
          />
        </label>
        <label>
          Daily earnings target (₹)
          <input
            type="number"
            value={brief.earningsTarget}
            onChange={(e) => setBrief({ ...brief, earningsTarget: Number(e.target.value) || 0 })}
            onBlur={() => void saveBrief(brief)}
          />
        </label>
        <label className="jv-check">
          <input type="checkbox" checked={brief.includeWeather} onChange={(e) => void saveBrief({ ...brief, includeWeather: e.target.checked })} />
          Include weather
        </label>
        <label className="jv-check">
          <input type="checkbox" checked={brief.includeReminders} onChange={(e) => void saveBrief({ ...brief, includeReminders: e.target.checked })} />
          Include today’s reminders
        </label>
        <label className="jv-check">
          <input type="checkbox" checked={brief.includeEarnings} onChange={(e) => void saveBrief({ ...brief, includeEarnings: e.target.checked })} />
          Include earnings target &amp; expenses
        </label>
        <label className="jv-check">
          <input type="checkbox" checked={brief.includeNews} onChange={(e) => void saveBrief({ ...brief, includeNews: e.target.checked })} />
          Include traffic &amp; local news
        </label>
        {briefMsg && <p className="jv-hint" style={{ color: '#9ef0b0' }}>{briefMsg}</p>}
        <p className="jv-hint">
          Overlay permission: <b style={{ color: overlayGranted ? '#9ef0b0' : '#ffb8a0' }}>{overlayGranted ? 'GRANTED' : 'NOT GRANTED'}</b>
        </p>
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginTop: 6 }}>
          <button type="button" className="jv-reset" onClick={onRunBriefing}>Good morning briefing</button>
          <button type="button" className="jv-reset" onClick={onOpenExpenses}>Expenses summary</button>
          <button
            type="button"
            className="jv-reset"
            onClick={() => {
              void requestOverlayPermission().then((granted) => setOverlayGranted(granted));
            }}
          >
            Allow overlay launch
          </button>
          <button type="button" className="jv-reset" onClick={refreshPerms}>Refresh status</button>
        </div>

        <hr style={{ border: 0, borderTop: '1px solid rgba(255,255,255,0.1)', margin: '14px 0 8px' }} />
        <div style={{ fontSize: 16, fontWeight: 500, color: 'var(--text)' }}>Item rates</div>
        <p className="jv-hint" style={{ fontSize: 12, opacity: 0.78 }}>
          Voice &amp; chat expense parser uses these default rates. Editing affects future saves only.
        </p>
        <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
          {rates.map((item, idx) => (
            <div key={item.key} style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <input
                value={item.name}
                aria-label="Item name"
                onChange={(e) => {
                  const val = e.target.value;
                  setRates((prev) => prev.map((r, i) => (i === idx ? { ...r, name: val } : r)));
                }}
                onBlur={() => void persistRates(rates)}
                style={{ flex: 1, minWidth: 0, height: 42, padding: '0 10px', borderRadius: 12, border: '1px solid var(--edge)', background: '#1d0b0b', color: 'var(--text)', fontSize: 14 }}
              />
              <input
                type="number"
                inputMode="decimal"
                aria-label={`${item.name} rate`}
                value={item.rate}
                onChange={(e) => {
                  const num = Number(e.target.value);
                  setRates((prev) => prev.map((r, i) => (i === idx ? { ...r, rate: Number.isFinite(num) ? num : 0 } : r)));
                }}
                onBlur={() => void persistRates(rates)}
                style={{ width: 82, height: 42, padding: '0 10px', borderRadius: 12, border: '1px solid var(--edge)', background: '#1d0b0b', color: 'var(--text)', fontSize: 14, textAlign: 'right' }}
              />
              <button
                type="button"
                className="jv-reset"
                style={{ height: 42, padding: '0 10px', fontSize: 12, color: '#ff9b9b', borderColor: 'rgba(255,100,100,0.35)' }}
                onClick={() => void persistRates(rates.filter((_, i) => i !== idx))}
              >
                ×
              </button>
            </div>
          ))}
        </div>
        <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginTop: 6 }}>
          <input
            value={newRateName}
            onChange={(e) => setNewRateName(e.target.value)}
            placeholder="New item (e.g. Puffs)"
            style={{ flex: 1, minWidth: 0, height: 42, padding: '0 10px', borderRadius: 12, border: '1px solid var(--edge)', background: '#1d0b0b', color: 'var(--text)', fontSize: 14 }}
          />
          <input
            type="number"
            inputMode="decimal"
            value={newRateVal}
            onChange={(e) => setNewRateVal(e.target.value)}
            placeholder="₹"
            style={{ width: 82, height: 42, padding: '0 10px', borderRadius: 12, border: '1px solid var(--edge)', background: '#1d0b0b', color: 'var(--text)', fontSize: 14, textAlign: 'right' }}
          />
          <button
            type="button"
            className="jv-reset"
            style={{ height: 42, padding: '0 12px', fontSize: 13 }}
            disabled={!newRateName.trim() || !newRateVal.trim()}
            onClick={() => void handleAddRate()}
          >
            Add
          </button>
        </div>
        {rateMsg && <p className="jv-hint" style={{ color: '#9ef0b0' }}>{rateMsg}</p>}
      </fieldset>
      )}

      {showNotif && (
      <fieldset>
        {section === 'all' && <legend>Notification Reader</legend>}
        <p className="jv-hint">
          Notification access: <b style={{ color: notif.permissionGranted ? '#9ef0b0' : '#ffb8a0' }}>{notif.permissionGranted ? 'GRANTED' : 'NOT GRANTED'}</b>
        </p>
        {!notif.permissionGranted && (
          <>
            <p className="jv-hint" style={{ color: '#ffd1b8', lineHeight: 1.5 }}>
              Sideloaded app ആയതിനാൽ Android ഇത് &ldquo;Restricted setting&rdquo; ആയി ബ്ലോക്ക് ചെയ്തേക്കാം. ഈ ക്രമത്തിൽ ചെയ്യുക:<br />
              <b>Settings &gt; Apps &gt; Ultron &gt; ⋮ (മുകളിലെ മൂന്ന് കുത്തുകൾ) &gt; Allow restricted settings &gt; തുടർന്ന് Notification access അനുവദിക്കുക.</b>
            </p>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginBottom: 6 }}>
              <button
                type="button"
                className="jv-reset"
                onClick={() => {
                  void openAppInfoSettings();
                }}
              >
                1. Open Ultron App Info (⋮ Allow restricted)
              </button>
              <button
                type="button"
                className="jv-reset"
                onClick={() => {
                  void openNotifReaderSettings();
                }}
              >
                2. Grant Notification Access
              </button>
            </div>
          </>
        )}
        <button type="button" className="jv-reset" onClick={refreshPerms}>
          Refresh permission status
        </button>
        <label className="jv-check">
          <input type="checkbox" checked={notif.enabled} onChange={(e) => void saveNotif({ enabled: e.target.checked })} />
          Read notifications aloud
        </label>
        <label className="jv-check">
          <input type="checkbox" checked={notif.readWhatsApp} onChange={(e) => void saveNotif({ readWhatsApp: e.target.checked })} />
          WhatsApp messages
        </label>
        <label className="jv-check">
          <input type="checkbox" checked={notif.readCalls} onChange={(e) => void saveNotif({ readCalls: e.target.checked })} />
          Incoming calls
        </label>
        <label className="jv-check">
          <input type="checkbox" checked={notif.readSms} onChange={(e) => void saveNotif({ readSms: e.target.checked })} />
          SMS messages
        </label>
        <label className="jv-check">
          <input type="checkbox" checked={notif.muteDuringCall} onChange={(e) => void saveNotif({ muteDuringCall: e.target.checked })} />
          Mute during active call
        </label>
        <p className="jv-hint">
          Privacy: Notification text ഒരിക്കലും സെർവറിലേക്കോ LLM-ലേക്കോ അയക്കുന്നില്ല (local TTS മാത്രം). OTP, verification code, UPI, card, banking notifications കോഡിൽ തന്നെ ബ്ലോക്ക് ചെയ്താണ് പ്രവർത്തിക്കുന്നത്.
        </p>
      </fieldset>
      )}
    </>
  );
}
