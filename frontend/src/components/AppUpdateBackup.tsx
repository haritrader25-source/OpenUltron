import { useEffect, useRef, useState, type ChangeEvent } from 'react';
import {
  checkForUpdate,
  exportBackup,
  getAppInfo,
  importBackup,
  openUpdateUrl,
  type AppInfo,
  type UpdateCheckResult,
} from '../lib/phone';

type Props = {
  onRestored?: () => void;
};

/**
 * Settings section for Android:
 * - Shows installed versionName & versionCode
 * - Checks GitHub Releases for newer signed Ultron-*.apk builds (in-place update, same keystore)
 * - Exports / imports non-secret backup JSON (memory, reminders + alarms, chat context, wake calibration, settings)
 */
export function AppUpdateBackup({ onRestored }: Props) {
  const [info, setInfo] = useState<AppInfo | null>(null);
  const [checking, setChecking] = useState(false);
  const [update, setUpdate] = useState<UpdateCheckResult | null>(null);
  const [busy, setBusy] = useState(false);
  const [backupMsg, setBackupMsg] = useState('');
  const [backupErr, setBackupErr] = useState('');
  const [lastExportJson, setLastExportJson] = useState('');
  const [showPaste, setShowPaste] = useState(false);
  const [pasteJson, setPasteJson] = useState('');
  const fileRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    void getAppInfo().then(setInfo);
  }, []);

  const handleCheckUpdate = async () => {
    setChecking(true);
    setUpdate(null);
    const current = info?.versionName && info.versionName !== 'unknown' ? info.versionName : (await getAppInfo()).versionName;
    const res = await checkForUpdate(current);
    setUpdate(res);
    setChecking(false);
  };

  const handleDownload = async () => {
    if (!update?.downloadUrl) return;
    try {
      await openUpdateUrl(update.downloadUrl);
    } catch (e) {
      setBackupErr(e instanceof Error ? e.message : String(e));
    }
  };

  const handleExport = async () => {
    setBusy(true);
    setBackupErr('');
    setBackupMsg('');
    try {
      const res = await exportBackup();
      setLastExportJson(res.json);
      if (res.saved) {
        setBackupMsg(`Saved to ${res.location}. API keys are excluded for safety.`);
      } else {
        setBackupMsg(`Could not write file (${res.error || 'storage error'}). Tap "Copy backup JSON" below to save it.`);
      }
    } catch (e) {
      setBackupErr(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  };

  const handleCopyJson = async () => {
    if (!lastExportJson) return;
    try {
      await navigator.clipboard.writeText(lastExportJson);
      setBackupMsg('Backup JSON copied to clipboard.');
    } catch {
      setBackupErr('Could not access clipboard. Share/save the file from Downloads.');
    }
  };

  const runImport = async (raw: string) => {
    setBusy(true);
    setBackupErr('');
    setBackupMsg('');
    try {
      const res = await importBackup(raw);
      if (res.ok) {
        setBackupMsg(`${res.summary}. Restart app or close Settings to apply all restored preferences.`);
        setPasteJson('');
        setShowPaste(false);
        onRestored?.();
      } else {
        setBackupErr(res.error || 'Import failed.');
      }
    } catch (e) {
      setBackupErr(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  };

  const handleFile = async (e: ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    e.target.value = '';
    if (!file) return;
    const text = await file.text();
    await runImport(text);
  };

  return (
    <fieldset>
      <legend>App &amp; Backup</legend>
      <p className="jv-hint">
        Installed:{' '}
        <b>
          Ultron v{info?.versionName ?? '…'}
          {info?.versionCode ? ` (code ${info.versionCode})` : ''}
        </b>
      </p>

      <button type="button" className="jv-reset" disabled={checking} onClick={() => void handleCheckUpdate()}>
        {checking ? 'Checking for updates…' : 'Check for updates'}
      </button>

      {update && (
        <div style={{ marginTop: 6 }}>
          {update.error ? (
            <p className="jv-hint" style={{ color: '#ff9b9b' }}>
              Update check failed: {update.error}
            </p>
          ) : update.updateAvailable ? (
            <>
              <p className="jv-hint" style={{ color: '#9ef0b0' }}>
                Update available: <b>v{update.latestVersion}</b> ({update.apkName}). Same signing key — installs over current app without losing data.
              </p>
              <button type="button" className="jv-reset" onClick={() => void handleDownload()}>
                Download {update.apkName}
              </button>
            </>
          ) : (
            <p className="jv-hint">Up to date (latest: v{update.latestVersion}).</p>
          )}
        </div>
      )}

      <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginTop: 8 }}>
        <button type="button" className="jv-reset" disabled={busy} onClick={() => void handleExport()}>
          Export backup
        </button>
        <button type="button" className="jv-reset" disabled={busy} onClick={() => fileRef.current?.click()}>
          Import backup file
        </button>
        <button type="button" className="jv-reset" disabled={busy} onClick={() => setShowPaste((v) => !v)}>
          {showPaste ? 'Hide paste' : 'Paste backup JSON'}
        </button>
        {lastExportJson && (
          <button type="button" className="jv-reset" onClick={() => void handleCopyJson()}>
            Copy JSON
          </button>
        )}
      </div>

      <input
        ref={fileRef}
        type="file"
        accept="application/json,.json"
        style={{ display: 'none' }}
        onChange={(e) => void handleFile(e)}
      />

      {showPaste && (
        <div style={{ marginTop: 8, display: 'flex', flexDirection: 'column', gap: 6 }}>
          <textarea
            value={pasteJson}
            onChange={(e) => setPasteJson(e.target.value)}
            placeholder='Paste {"format":"openultron-backup",...}'
            rows={4}
            style={{ width: '100%', fontSize: 11, fontFamily: 'monospace' }}
          />
          <button
            type="button"
            className="jv-reset"
            disabled={busy || !pasteJson.trim()}
            onClick={() => void runImport(pasteJson)}
          >
            Restore pasted backup
          </button>
        </div>
      )}

      {backupMsg && <p className="jv-hint" style={{ color: '#9ef0b0', marginTop: 6 }}>{backupMsg}</p>}
      {backupErr && <p className="jv-hint" style={{ color: '#ff9b9b', marginTop: 6 }}>{backupErr}</p>}
      <p className="jv-hint">
        Backs up settings, long-term memory, reminders (auto-reschedules alarms), chat context, and wake calibration. API keys stay excluded in the secure Android keystore.
      </p>
    </fieldset>
  );
}
