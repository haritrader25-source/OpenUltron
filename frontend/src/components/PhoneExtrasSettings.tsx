import { useEffect, useState } from 'react';
import {
  getBriefingConfig,
  getNotifReaderStatus,
  openNotifReaderSettings,
  requestOverlayPermission,
  saveBriefingConfig,
  saveNotifReaderConfig,
  type BriefingConfig,
  type NotifReaderConfig,
} from '../lib/phone';

type Props = {
  onRunBriefing: () => void;
  onOpenExpenses: () => void;
};

export function PhoneExtrasSettings({ onRunBriefing, onOpenExpenses }: Props) {
  const [brief, setBrief] = useState<BriefingConfig>({
    city: 'Kochi',
    earningsTarget: 1500,
    includeWeather: true,
    includeReminders: true,
    includeEarnings: true,
    includeNews: true,
  });
  const [briefMsg, setBriefMsg] = useState('');
  const [notif, setNotif] = useState<NotifReaderConfig>({
    permissionGranted: false,
    enabled: false,
    readWhatsApp: true,
    readCalls: true,
    readSms: false,
    muteDuringCall: true,
  });

  useEffect(() => {
    void getBriefingConfig().then(setBrief);
    void getNotifReaderStatus().then(setNotif);
  }, []);

  const saveBrief = async (next: BriefingConfig) => {
    setBrief(next);
    await saveBriefingConfig(next);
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
  };

  return (
    <>
      <fieldset>
        <legend>Daily Briefing &amp; Expenses</legend>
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
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginTop: 6 }}>
          <button type="button" className="jv-reset" onClick={onRunBriefing}>Good morning briefing</button>
          <button type="button" className="jv-reset" onClick={onOpenExpenses}>Expenses summary</button>
          <button type="button" className="jv-reset" onClick={() => void requestOverlayPermission()}>Allow overlay launch</button>
        </div>
      </fieldset>

      <fieldset>
        <legend>Notification Reader</legend>
        <p className="jv-hint">
          Notification access: <b>{notif.permissionGranted ? 'GRANTED' : 'NOT GRANTED'}</b>
        </p>
        {!notif.permissionGranted && (
          <button
            type="button"
            className="jv-reset"
            onClick={() => {
              void openNotifReaderSettings();
            }}
          >
            Grant Notification Access
          </button>
        )}
        <button type="button" className="jv-reset" onClick={() => void getNotifReaderStatus().then(setNotif)}>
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
          Privacy: OTPs, verification codes, UPI, card, and banking notifications are always blocked and never read aloud.
        </p>
      </fieldset>
    </>
  );
}
