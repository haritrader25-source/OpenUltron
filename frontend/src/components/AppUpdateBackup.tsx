import { useEffect, useRef, useState, type ChangeEvent } from 'react';
import {
  checkPrivateUpdate,
  exportBackup,
  getAppInfo,
  getBackupStatus,
  getPrivateUpdateStatus,
  getUpdateConfig,
  importBackup,
  pickBackupFolder,
  requestInstallPermission,
  saveUpdateConfig,
  startPrivateUpdateDownload,
  type AppInfo,
  type BackupStatus,
  type PrivateUpdateCheck,
  type UpdateConfig,
  type UpdateDownloadStatus,
} from '../lib/phone';

type Props = {
  onRestored?: () => void;
  mode?: 'all' | 'updates' | 'backup';
  onSummary?: (s: {
    versionName?: string;
    versionCode?: number;
    updateAvailable?: boolean;
    latestVersion?: string;
    lastAutoAt?: string;
  }) => void;
};

const LAST_CHECK_KEY = 'ultron_update_last_checked';

/**
 * Settings section for Android:
 * - Shows installed versionName & versionCode
 * - Private Update Server (Cloudflare Worker proxy URL + UPDATE_PASSWORD, encrypted in Android Keystore) inside collapsed Advanced expander
 * - In-app Check / Download with live progress / Install permission / FileProvider install (auto-backup first)
 * - Daily + pre-update auto-backup to user-chosen SAF folder (fallback Downloads/), plus Export / Import JSON
 */
export function AppUpdateBackup({ onRestored, mode = 'all', onSummary }: Props) {
  const [info, setInfo] = useState<AppInfo | null>(null);
  const [cfg, setCfg] = useState<UpdateConfig>({ workerUrl: '', hasPassword: false, canInstall: false });
  const [urlDraft, setUrlDraft] = useState('');
  const [passDraft, setPassDraft] = useState('');
  const [cfgMsg, setCfgMsg] = useState('');
  const [checking, setChecking] = useState(false);
  const [lastChecked, setLastChecked] = useState(() => {
    try {
      return localStorage.getItem(LAST_CHECK_KEY) || '';
    } catch {
      return '';
    }
  });
  const [update, setUpdate] = useState<PrivateUpdateCheck | null>(null);
  const [dl, setDl] = useState<UpdateDownloadStatus | null>(null);

  const [backupStatus, setBackupStatus] = useState<BackupStatus | null>(null);
  const [busy, setBusy] = useState(false);
  const [backupMsg, setBackupMsg] = useState('');
  const [backupErr, setBackupErr] = useState('');
  const [lastExportJson, setLastExportJson] = useState('');
  const [showPaste, setShowPaste] = useState(false);
  const [pasteJson, setPasteJson] = useState('');
  const fileRef = useRef<HTMLInputElement>(null);

  const emitSummary = (
    ai: AppInfo | null,
    bs: BackupStatus | null,
    upd: PrivateUpdateCheck | null,
  ) => {
    onSummary?.({
      versionName: ai?.versionName,
      versionCode: ai?.versionCode,
      updateAvailable: !!(upd?.ok && upd.updateAvailable),
      latestVersion: upd?.latestVersion,
      lastAutoAt: bs?.lastAutoAt,
    });
  };

  const refresh = async () => {
    const [ai, uc, bs] = await Promise.all([getAppInfo(), getUpdateConfig(), getBackupStatus()]);
    setInfo(ai);
    setCfg(uc);
    setUrlDraft(uc.workerUrl);
    setBackupStatus(bs);
    emitSummary(ai, bs, update);
  };

  useEffect(() => {
    void refresh();
  }, []);

  // Poll live download progress while backing up / downloading / installing.
  useEffect(() => {
    if (!dl || (dl.state !== 'backing_up' && dl.state !== 'downloading')) return;
    const id = window.setInterval(() => {
      void getPrivateUpdateStatus()
        .then((st) => {
          setDl(st);
          if (st.state === 'installing' || st.state === 'error' || st.state === 'needs_permission') {
            window.clearInterval(id);
            void getBackupStatus().then((bs) => {
              setBackupStatus(bs);
              emitSummary(info, bs, update);
            });
          }
        })
        .catch(() => undefined);
    }, 350);
    return () => window.clearInterval(id);
  }, [dl?.state]);

  const handleSaveServer = async () => {
    setCfgMsg('');
    const res = await saveUpdateConfig(urlDraft, passDraft);
    if (res.ok) {
      setPassDraft('');
      const uc = await getUpdateConfig();
      setCfg(uc);
      setCfgMsg('Private update server saved (password encrypted in Android Keystore).');
    } else {
      setCfgMsg(res.error || 'Could not save update server.');
    }
  };

  const handleCheckUpdate = async () => {
    setChecking(true);
    setUpdate(null);
    const res = await checkPrivateUpdate();
    setUpdate(res);
    const stamp = new Date().toLocaleString('en-GB', {
      day: 'numeric',
      month: 'short',
      hour: '2-digit',
      minute: '2-digit',
    });
    setLastChecked(stamp);
    try {
      localStorage.setItem(LAST_CHECK_KEY, stamp);
    } catch {
      /* ignore */
    }
    emitSummary(info, backupStatus, res);
    setChecking(false);
  };

  const handleDownloadAndInstall = async () => {
    if (!update?.assetId || !update?.apkName) return;
    const st = await startPrivateUpdateDownload(update.assetId, update.apkName, update.size ?? 0);
    setDl(st);
  };

  const handlePickFolder = async () => {
    try {
      await pickBackupFolder();
      setBackupMsg('Choose a folder, then tap Refresh folder status.');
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
        setBackupMsg(`Saved to ${res.location}. API keys excluded.`);
      } else {
        setBackupMsg(`Could not write file (${res.error || 'storage error'}). Tap "Copy JSON" below.`);
      }
      setBackupStatus(await getBackupStatus());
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
      setBackupErr('Could not access clipboard.');
    }
  };

  const runImport = async (raw: string) => {
    setBusy(true);
    setBackupErr('');
    setBackupMsg('');
    try {
      const res = await importBackup(raw);
      if (res.ok) {
        setBackupMsg(`${res.summary}. Restart app or close Settings to apply all preferences.`);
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
    await runImport(await file.text());
  };

  const fmtMb = (b: number) => `${(b / (1024 * 1024)).toFixed(1)} MB`;

  const showUpdates = mode === 'all' || mode === 'updates';
  const showBackup = mode === 'all' || mode === 'backup';

  return (
    <>
      {showUpdates && (
        <fieldset>
          {mode === 'all' && <legend>App Updates</legend>}
          <p className="jv-hint">
            Installed: <b>Ultron v{info?.versionName ?? '…'}{info?.versionCode ? ` (code ${info.versionCode})` : ''}</b>
          </p>

          <button
            type="button"
            className="jv-reset"
            style={{ width: '100%', height: 52, fontSize: 15, fontWeight: 600, background: 'var(--acc)', color: '#fff', borderColor: 'transparent' }}
            disabled={checking}
            onClick={() => void handleCheckUpdate()}
          >
            {checking ? 'Checking…' : 'Check update'}
          </button>
          {lastChecked && (
            <p className="jv-hint" style={{ opacity: 0.72, fontSize: 12 }}>
              Last checked: {lastChecked}
            </p>
          )}

          {update && (
            <div style={{ marginTop: 6 }}>
              {!update.ok ? (
                <p className="jv-hint" style={{ color: '#ff9b9b' }}>
                  {update.error || 'അപ്ഡേറ്റ് പരിശോധിക്കാനായില്ല.'}
                </p>
              ) : update.updateAvailable ? (
                <>
                  <p className="jv-hint" style={{ color: '#9ef0b0' }}>
                    Update available: <b>v{update.latestVersion}</b> ({update.apkName}
                    {update.size ? `, ${fmtMb(update.size)}` : ''}).
                  </p>
                  {update.changelog && (
                    <p className="jv-hint" style={{ whiteSpace: 'pre-wrap' }}>{update.changelog}</p>
                  )}
                  <button
                    type="button"
                    className="jv-reset"
                    style={{ width: '100%' }}
                    disabled={dl?.state === 'downloading' || dl?.state === 'backing_up'}
                    onClick={() => void handleDownloadAndInstall()}
                  >
                    Download &amp; Install v{update.latestVersion}
                  </button>
                </>
              ) : (
                <p className="jv-hint" style={{ color: '#9ef0b0' }}>
                  Latest version aanu (v{update.latestVersion || info?.versionName || '…'}).
                </p>
              )}
            </div>
          )}

          {dl && dl.state !== 'idle' && (
            <div style={{ marginTop: 6 }}>
              {dl.state === 'downloading' && (
                <div style={{ height: 8, borderRadius: 99, background: 'rgba(255,255,255,0.12)', overflow: 'hidden', marginBottom: 4 }}>
                  <div style={{ width: `${dl.percent}%`, height: '100%', background: 'linear-gradient(90deg, #ff6b6b, #ffa07a)' }} />
                </div>
              )}
              <p className="jv-hint" style={{ color: dl.state === 'error' ? '#ff9b9b' : '#e8dcd9' }}>
                {dl.state === 'downloading'
                  ? `Downloading ${dl.percent}% (${fmtMb(dl.downloadedBytes)} / ${dl.totalBytes > 0 ? fmtMb(dl.totalBytes) : '?'})`
                  : dl.statusText || dl.error}
              </p>
              {dl.state === 'needs_permission' && (
                <button type="button" className="jv-reset" onClick={() => void requestInstallPermission()}>
                  Allow “Install unknown apps”
                </button>
              )}
            </div>
          )}

          <details style={{ marginTop: 8 }}>
            <summary>Advanced</summary>
            <label>
              Private Update Worker URL
              <input
                value={urlDraft}
                onChange={(e) => setUrlDraft(e.target.value)}
                placeholder="https://my-worker.subdomain.workers.dev"
                spellCheck={false}
              />
            </label>
            <p className="jv-hint" style={{ opacity: 0.78 }}>
              Deploy ചെയ്ത നിന്റെ യഥാർത്ഥ Cloudflare Worker URL മാത്രം ഇവിടെ paste ചെയ്യുക (placeholder URL പ്രവർത്തിക്കില്ല).
            </p>
            <label>
              Update Password {cfg.hasPassword ? '(saved)' : ''}
              <input
                type="password"
                value={passDraft}
                onChange={(e) => setPassDraft(e.target.value)}
                placeholder={cfg.hasPassword ? 'Leave blank to keep current password' : 'Enter UPDATE_PASSWORD'}
              />
            </label>
            <button type="button" className="jv-reset" onClick={() => void handleSaveServer()}>
              Save update server
            </button>
            {cfgMsg && <p className="jv-hint" style={{ color: cfgMsg.includes('saved') ? '#9ef0b0' : '#ff9b9b' }}>{cfgMsg}</p>}
          </details>
        </fieldset>
      )}

      {showBackup && (
        <fieldset>
          {mode === 'all' && <legend>Backup &amp; Data</legend>}
          <p className="jv-hint">
            Backup folder: <b>{backupStatus?.folderLabel ?? 'Downloads (default)'}</b>
            {backupStatus?.lastAutoAt ? ` · Last auto: ${backupStatus.lastAutoAt}` : ''}
          </p>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginTop: 4 }}>
            <button type="button" className="jv-reset" onClick={() => void handlePickFolder()}>
              Choose backup folder
            </button>
            <button
              type="button"
              className="jv-reset"
              onClick={() =>
                void getBackupStatus().then((bs) => {
                  setBackupStatus(bs);
                  emitSummary(info, bs, update);
                })
              }
            >
              Refresh folder
            </button>
            <button type="button" className="jv-reset" disabled={busy} onClick={() => void handleExport()}>
              Export backup
            </button>
            <button type="button" className="jv-reset" disabled={busy} onClick={() => fileRef.current?.click()}>
              Import backup
            </button>
            <button type="button" className="jv-reset" disabled={busy} onClick={() => setShowPaste((v) => !v)}>
              {showPaste ? 'Hide paste' : 'Paste JSON'}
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
              <button type="button" className="jv-reset" disabled={busy || !pasteJson.trim()} onClick={() => void runImport(pasteJson)}>
                Restore pasted backup
              </button>
            </div>
          )}

          {backupMsg && <p className="jv-hint" style={{ color: '#9ef0b0', marginTop: 6 }}>{backupMsg}</p>}
          {backupErr && <p className="jv-hint" style={{ color: '#ff9b9b', marginTop: 6 }}>{backupErr}</p>}
          <p className="jv-hint">
            Daily auto-backup + pre-update backup save settings, memory, reminders (reschedules alarms), chat context, wake calibration, expenses, briefing, and notification reader settings. API keys &amp; update password are excluded.
          </p>
        </fieldset>
      )}
    </>
  );
}
