/**
 * The Android app's link to the desktop Ultron.
 *
 * Synced: the PC answered at the saved Tailscale address with the pairing key,
 * so the phone uses the PC's brain, tools, voice and shared history.
 * Standalone: no PC in reach, so the phone talks to a cloud model with the
 * user's own key, speaks with Android's voice, and queues chat lines to upload
 * to the PC's history on the next sync.
 *
 * On the PC (browser HUD or desktop app) none of this applies: hub() is '' and
 * every call stays same-origin, exactly as before.
 */
import { invoke } from '@tauri-apps/api/core';
import { authHeaders, isTauri } from './api';
import { copyPcKeys, type Paid, type Provider } from './brain';
import { parseTailnetAddress } from './qr';
import { getLinkSecrets, LINK_SECRET_KEYS, saveLinkSecrets, useVault, type LinkSecrets } from './vault';

export type PhoneLink = {
  address: string; // https://my-pc.tail1234.ts.net (from Settings on the PC)
  key: string; // pairing key shown on the PC
  cloudBase: string; // OpenAI-compatible endpoint for standalone mode
  cloudKey: string;
  cloudModel: string;
  standalone: boolean; // chosen in Settings: never use the PC
  nvidia: string; // free keys, added in the setup screen (lib/brain.ts)
  openrouter: string;
  google: string;
  claude: string;
  openai: string;
  paid: Paid | ''; // the one paid AI you switched on, if any
  off: Provider[]; // free ones you switched off
  gemmaFirst: boolean;
};

const LINK = 'ultron.phone';
const QUEUE = 'ultron.phone.queue';
const DEFAULTS: PhoneLink = {
  address: '',
  key: '',
  cloudBase: 'https://openrouter.ai/api/v1',
  cloudKey: '',
  cloudModel: 'google/gemini-2.5-flash',
  standalone: false,
  nvidia: '',
  openrouter: '',
  google: '',
  claude: '',
  openai: '',
  paid: '',
  off: [],
  gemmaFirst: false,
};

export const onPhone = (): boolean => isTauri() && /Android/i.test(navigator.userAgent);

export function loadLink(): PhoneLink {
  try {
    const raw = JSON.parse(localStorage.getItem(LINK) || '{}') as Partial<PhoneLink>;
    return useVault() ? { ...DEFAULTS, ...raw, ...getLinkSecrets() } : { ...DEFAULTS, ...raw };
  } catch {
    return DEFAULTS;
  }
}

export function saveLink(l: PhoneLink): void {
  const cleanAddress = l.address.trim().replace(/\/+$/, '');
  const full = { ...l, address: cleanAddress };
  if (useVault()) {
    const publicPart: Record<string, unknown> = { ...full };
    const secrets: LinkSecrets = {};
    for (const k of LINK_SECRET_KEYS) {
      if (l[k]) secrets[k] = l[k];
      delete publicPart[k];
    }
    void saveLinkSecrets(secrets, publicPart, full);
    return;
  }
  localStorage.setItem(LINK, JSON.stringify(full));
}

let synced = false;
export const isSynced = (): boolean => !onPhone() || synced;

/** Prefix for Ultron API calls: '' on the PC, the PC's address on a synced phone. */
export const hub = (): string => (onPhone() && synced ? loadLink().address : '');

/** Is the PC reachable right now? Updates hub(). On sync, uploads queued chat. */
export async function checkLink(): Promise<boolean> {
  if (!onPhone()) return true;
  const { address, key, standalone, paid } = loadLink();
  const safeAddress = parseTailnetAddress(address);
  let ok = false;
  if (safeAddress && key && !standalone) {
    try {
      const r = await fetch(`${safeAddress}/v1/ultron/phone`, {
        headers: { 'X-Ultron-Phone': key },
        signal: AbortSignal.timeout(3000),
      });
      ok = r.ok;
    } catch {
      ok = false;
    }
  }
  const was = synced;
  synced = ok;
  if (ok && !was && safeAddress) await Promise.all([flushQueue(), copyPcKeys(safeAddress, key, !!paid)]);
  return ok;
}

// ------------------------------------------------------------- shared history
export type HistoryEntry = { id: string; ts: number; role: 'user' | 'ultron'; text: string; from?: string };

function readQueue(): HistoryEntry[] {
  try {
    return JSON.parse(localStorage.getItem(QUEUE) || '[]');
  } catch {
    return [];
  }
}

async function postHistory(entries: HistoryEntry[], headers: Record<string, string>): Promise<boolean> {
  try {
    const r = await fetch(`${hub()}/v1/ultron/history`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', ...headers },
      body: JSON.stringify({ entries }),
    });
    return r.ok;
  } catch {
    return false;
  }
}

async function flushQueue(): Promise<void> {
  const q = readQueue();
  if (q.length && (await postHistory(q, authHeaders()))) localStorage.removeItem(QUEUE);
}

/** Store one exchange in the shared history (or queue it until the PC is back). */
export async function logTurn(user: string, reply: string): Promise<void> {
  const ts = Date.now() / 1000;
  const from = onPhone() ? 'phone' : 'pc';
  const id = () => `${from}-${crypto.randomUUID()}`;
  const entries: HistoryEntry[] = [
    { id: id(), ts, role: 'user', text: user, from },
    { id: id(), ts: ts + 0.001, role: 'ultron', text: reply, from },
  ];
  if (isSynced() && (await postHistory(entries, authHeaders()))) return;
  if (onPhone()) localStorage.setItem(QUEUE, JSON.stringify([...readQueue(), ...entries].slice(-400)));
}

export async function fetchHistory(limit = 30): Promise<HistoryEntry[]> {
  if (!isSynced()) return readQueue().slice(-limit);
  try {
    const r = await fetch(`${hub()}/v1/ultron/history?limit=${limit}`, { headers: authHeaders() });
    return r.ok ? ((await r.json()).entries as HistoryEntry[]) : [];
  } catch {
    return [];
  }
}

// ------------------------------------------------- Android speech in and out
// Android's WebView has no Web Speech API, so the app's VoicePlugin (Kotlin)
// uses the phone's own recognizer and text-to-speech.

export type ListenResult = { text: string; done?: boolean; reason?: string };

/** Listen for one sentence with completion metadata (done/reason on timeout/watchdog/manual stop). */
export async function listenOnceDetailed(lang: string, fromWake = false): Promise<ListenResult> {
  const r = await invoke<Partial<ListenResult>>('plugin:ultronvoice|listen', { lang, fromWake });
  return { text: r?.text ?? '', done: !!r?.done, reason: r?.reason };
}

/** Listen for one sentence. Resolves '' on silence or no match. */
export async function listenOnce(lang: string): Promise<string> {
  const r = await listenOnceDetailed(lang, false);
  return r.text;
}

export async function speakNative(text: string, lang: string): Promise<void> {
  await invoke('plugin:ultronvoice|speak', { text, lang });
}

export function stopNative(resumeWake = true, reason = 'manual_stop'): void {
  void invoke('plugin:ultronvoice|stop', { resumeWake, reason }).catch(() => undefined);
}

export type WakeSensitivityLevel = 'low' | 'medium' | 'high';

export type WakeStatus = {
  enabled: boolean;
  running: boolean;
  paused: boolean;
  status: string;
  debugState: string;
  rmsDb: number;
  rmsCount: number;
  entryCount: number;
  startCalledCount: number;
  onMainThread: boolean;
  readyFired: boolean;
  speechFired: boolean;
  blockedReason: string;
  partialText: string;
  restartCount: number;
  lastHeard: string;
  lastError: string;
  langMode: string;
  screenAtWake: string;
  lastWakeAlias: string;
  lastCompare: string;
  wakeCount: number;
  aliasCount: number;
  ourGroupLoaded: boolean;
  grammarEnabled: boolean;
  aliasList: string;
  ignoringBatteryOpt: boolean;
  permissionGranted: boolean;
  notificationPermissionGranted: boolean;
  wakeSeq: number;
  wakeText: string;
  wakeState: string;
  stateTrace: string;
  wakeOneShot: boolean;
  oneShotLog: string;
  exactAlarmGranted: boolean;
  reminderLog: string;
  lockedChatCount?: number;
  memoryCount?: number;
  wakeSensitivity?: WakeSensitivityLevel;
  wakeScoreLog?: string;
  activeThreshold?: number;
  calibratedThreshold?: number;
  calibrationMode?: 'off' | 'ultron' | 'noise';
  calUltronScoresJson?: string;
  calUltronWordsJson?: string;
  calNoiseMaxScore?: number;
  calNoiseMaxWord?: string;
  calNoiseHits?: number;
  calLastEvent?: string;
  calStartedAtMs?: number;
};

export async function startWakeWord(
  lang: string,
  requestPermissions = false,
  sensitivity: WakeSensitivityLevel = 'medium',
): Promise<WakeStatus> {
  return invoke<WakeStatus>('plugin:ultronvoice|start_wake', { lang, requestPermissions, sensitivity });
}

export async function setWakeSensitivity(sensitivity: WakeSensitivityLevel): Promise<WakeStatus> {
  return invoke<WakeStatus>('plugin:ultronvoice|set_wake_sensitivity', { sensitivity });
}

export async function runWakeCalibration(action: 'ultron' | 'noise' | 'off' | 'apply' | 'reset'): Promise<WakeStatus> {
  return invoke<WakeStatus>('plugin:ultronvoice|wake_calibration', { action });
}

export async function stopWakeWord(): Promise<WakeStatus> {
  return invoke<WakeStatus>('plugin:ultronvoice|stop_wake');
}

export async function pauseWakeWord(): Promise<WakeStatus> {
  return invoke<WakeStatus>('plugin:ultronvoice|pause_wake');
}

export async function resumeWakeWord(reason = 'tts_done'): Promise<WakeStatus> {
  return invoke<WakeStatus>('plugin:ultronvoice|resume_wake', { reason });
}

export async function getWakeStatus(): Promise<WakeStatus> {
  return invoke<WakeStatus>('plugin:ultronvoice|wake_status');
}

export async function getBatteryStatus(): Promise<{ ignoring: boolean }> {
  return invoke<{ ignoring: boolean }>('plugin:ultronvoice|battery_status');
}

export async function requestIgnoreBatteryOptimization(): Promise<{ ignoring: boolean }> {
  return invoke<{ ignoring: boolean }>('plugin:ultronvoice|request_battery_optimization');
}

export async function requestExactAlarmPermission(): Promise<{ granted: boolean }> {
  return invoke<{ granted: boolean }>('plugin:ultronvoice|request_exact_alarm');
}

export type LockedChatItem = {
  id: string;
  role: 'user' | 'ultron' | 'system';
  text: string;
  ts: number;
  time?: string;
};

export async function consumeLockedChat(): Promise<LockedChatItem[]> {
  try {
    const r = await invoke<{ itemsJson?: string }>('plugin:ultronvoice|consume_locked_chat');
    if (!r?.itemsJson) return [];
    const parsed = JSON.parse(r.itemsJson) as unknown;
    return Array.isArray(parsed) ? (parsed as LockedChatItem[]) : [];
  } catch {
    return [];
  }
}

export type LocalRouteResult = {
  handled: boolean;
  intent?: string;
  reply?: string;
  speechReply?: string;
  log?: string;
};

/** Shared deterministic offline router (memory, reminders, time, date/day, battery) — same code path as WakeWordService. */
export async function routeLocalCommand(
  text: string,
  prevUserText = '',
  source: 'mic' | 'typed' = 'typed',
): Promise<LocalRouteResult> {
  try {
    return await invoke<LocalRouteResult>('plugin:ultronvoice|route_local', { text, prevUserText, source });
  } catch (e) {
    const err = e instanceof Error ? e.message : String(e);
    return {
      handled: false,
      intent: 'none',
      log: `source=${source}, transcript="${text}", normalized="", intent=none, task="", time="", db_id=, scheduled=false, err="${err}"`,
    };
  }
}

export async function getLongTermMemoryPrompt(): Promise<{ prompt: string; count: number }> {
  try {
    const r = await invoke<{ prompt?: string; count?: number }>('plugin:ultronvoice|memory_prompt');
    return { prompt: r?.prompt ?? '', count: r?.count ?? 0 };
  } catch {
    return { prompt: '', count: 0 };
  }
}

export type ConvMessage = { role: 'user' | 'assistant'; content: string };

export async function getConversationContext(): Promise<{ currentTopic: string; history: ConvMessage[] }> {
  try {
    const r = await invoke<{ currentTopic?: string; historyJson?: string }>('plugin:ultronvoice|conv_context');
    let history: ConvMessage[] = [];
    if (r?.historyJson) {
      const parsed = JSON.parse(r.historyJson) as unknown;
      if (Array.isArray(parsed)) {
        history = parsed.filter(
          (m): m is ConvMessage =>
            !!m && typeof m === 'object' && ((m as ConvMessage).role === 'user' || (m as ConvMessage).role === 'assistant') && typeof (m as ConvMessage).content === 'string',
        );
      }
    }
    return { currentTopic: r?.currentTopic ?? '', history };
  } catch {
    return { currentTopic: '', history: [] };
  }
}

export function recordConversationTurn(user: string, assistant: string): void {
  void invoke('plugin:ultronvoice|conv_record_turn', { user, assistant }).catch(() => undefined);
}

export function clearConversationContext(): void {
  void invoke('plugin:ultronvoice|conv_clear').catch(() => undefined);
}

export type MediaPlan = {
  handled: boolean;
  app?: 'youtube' | 'spotify' | 'youtube_music';
  query?: string;
  display?: string;
  confirmText?: string;
  videoId?: string;
  url?: string;
  notInstalled?: boolean;
  offerYoutube?: boolean;
  log?: string;
  correctedText?: string;
};

export type LaunchMediaResult = {
  launched: boolean;
  foregroundConfirmed: boolean;
  intentUri?: string;
  error?: string;
  spokenText?: string;
  log?: string;
  needsOverlayPermission?: boolean;
};

/** Resolve YouTube / Spotify / YouTube Music playback commands (including pending_action yes / cheyy / open aakki / play cheyyanam). */
export async function planMediaCommand(text: string): Promise<MediaPlan> {
  try {
    return await invoke<MediaPlan>('plugin:ultronvoice|plan_media', { text });
  } catch (e) {
    console.warn('[ultron] plan_media failed:', e);
    return { handled: false };
  }
}

/** Launch the resolved media intent and verify foreground handoff before claiming success. */
export async function launchMedia(plan: Pick<MediaPlan, 'app' | 'query' | 'videoId' | 'url'>): Promise<LaunchMediaResult> {
  try {
    const r = await invoke<Partial<LaunchMediaResult>>('plugin:ultronvoice|launch_media', {
      app: plan.app ?? 'youtube',
      query: plan.query ?? '',
      videoId: plan.videoId ?? '',
      url: plan.url ?? '',
    });
    return {
      launched: !!r?.launched,
      foregroundConfirmed: !!r?.foregroundConfirmed,
      intentUri: r?.intentUri ?? '',
      error: r?.error ?? '',
      spokenText: r?.spokenText ?? '',
      log: r?.log ?? '',
      needsOverlayPermission: !!r?.needsOverlayPermission,
    };
  } catch (e) {
    const msg = e instanceof Error ? e.message : String(e);
    return {
      launched: false,
      foregroundConfirmed: false,
      error: msg,
      spokenText: `Failed to launch media: ${msg}`,
      log: `media:launch ok=false fg=false err="${msg}"`,
      needsOverlayPermission: false,
    };
  }
}

export async function requestOverlayPermission(): Promise<boolean> {
  try {
    const r = await invoke<{ granted?: boolean }>('plugin:ultronvoice|request_overlay_permission');
    return !!r?.granted;
  } catch {
    return false;
  }
}

export type LocalActivityEntry = { ts: number; tool: string; result: string };

export async function getLocalActivityLog(): Promise<LocalActivityEntry[]> {
  try {
    const r = await invoke<{ itemsJson?: string }>('plugin:ultronvoice|local_activity_log');
    if (!r?.itemsJson) return [];
    const parsed = JSON.parse(r.itemsJson) as unknown;
    return Array.isArray(parsed) ? (parsed as LocalActivityEntry[]) : [];
  } catch {
    return [];
  }
}

export async function clearLocalActivityLog(): Promise<void> {
  await invoke('plugin:ultronvoice|local_activity_clear').catch(() => undefined);
}

export type AppInfo = { packageName: string; versionName: string; versionCode: number };

export async function getAppInfo(): Promise<AppInfo> {
  try {
    const r = await invoke<Partial<AppInfo>>('plugin:ultronvoice|app_info');
    return {
      packageName: r?.packageName ?? 'com.ultron.phone',
      versionName: r?.versionName ?? '1.0.6',
      versionCode: r?.versionCode ?? 0,
    };
  } catch {
    return { packageName: 'com.ultron.phone', versionName: 'unknown', versionCode: 0 };
  }
}

export type UpdateConfig = { workerUrl: string; hasPassword: boolean; canInstall: boolean };

export async function getUpdateConfig(): Promise<UpdateConfig> {
  try {
    const r = await invoke<Partial<UpdateConfig>>('plugin:ultronvoice|update_config_get');
    return { workerUrl: r?.workerUrl ?? '', hasPassword: !!r?.hasPassword, canInstall: !!r?.canInstall };
  } catch {
    return { workerUrl: '', hasPassword: false, canInstall: false };
  }
}

export async function saveUpdateConfig(workerUrl: string, password: string): Promise<{ ok: boolean; error?: string }> {
  return invoke<{ ok: boolean; error?: string }>('plugin:ultronvoice|update_config_set', { workerUrl, password });
}

export type PrivateUpdateCheck = {
  ok: boolean;
  notConfigured?: boolean;
  currentVersion: string;
  latestVersion?: string;
  updateAvailable?: boolean;
  changelog?: string;
  apkName?: string;
  size?: number;
  assetId?: string;
  publishedAt?: string;
  error?: string;
};

export async function checkPrivateUpdate(): Promise<PrivateUpdateCheck> {
  try {
    return await invoke<PrivateUpdateCheck>('plugin:ultronvoice|update_check');
  } catch (e) {
    return { ok: false, currentVersion: 'unknown', error: e instanceof Error ? e.message : String(e) };
  }
}

export type UpdateDownloadStatus = {
  state: 'idle' | 'backing_up' | 'downloading' | 'installing' | 'needs_permission' | 'error';
  percent: number;
  downloadedBytes: number;
  totalBytes: number;
  error: string;
  statusText: string;
  canInstall: boolean;
};

export async function startPrivateUpdateDownload(assetId: string, apkName: string, expectedSize: number): Promise<UpdateDownloadStatus> {
  return invoke<UpdateDownloadStatus>('plugin:ultronvoice|update_start_download', {
    assetId,
    apkName,
    expectedSize,
    localStorageJson: collectBackupLocalStorageJson(),
  });
}

export async function getPrivateUpdateStatus(): Promise<UpdateDownloadStatus> {
  return invoke<UpdateDownloadStatus>('plugin:ultronvoice|update_status');
}

export async function requestInstallPermission(): Promise<boolean> {
  try {
    const r = await invoke<{ canInstall?: boolean }>('plugin:ultronvoice|update_request_install_permission');
    return !!r?.canInstall;
  } catch {
    return false;
  }
}

export type BackupStatus = {
  folderLabel: string;
  hasCustomFolder: boolean;
  lastAutoDay: string;
  lastAutoLocation: string;
  lastAutoAt: string;
};

export async function getBackupStatus(): Promise<BackupStatus> {
  try {
    return await invoke<BackupStatus>('plugin:ultronvoice|backup_status');
  } catch {
    return { folderLabel: 'Downloads (default)', hasCustomFolder: false, lastAutoDay: '', lastAutoLocation: '', lastAutoAt: '' };
  }
}

export async function pickBackupFolder(): Promise<void> {
  await invoke('plugin:ultronvoice|backup_pick_folder');
}

export async function runDailyAutoBackup(): Promise<{ ran: boolean; saved: boolean; location: string }> {
  try {
    return await invoke<{ ran: boolean; saved: boolean; location: string }>('plugin:ultronvoice|backup_auto_daily', {
      localStorageJson: collectBackupLocalStorageJson(),
    });
  } catch {
    return { ran: false, saved: false, location: '' };
  }
}

export type BackupExportResult = {
  saved: boolean;
  location: string;
  filename: string;
  json: string;
  error?: string;
};

const BACKUP_LS_KEYS = [
  'ultron.settings',
  'ultron.phone',
  'ultron.phone.queue',
  'ultron.phone.memory',
  'ultron.phone.city',
  'ultron.currentTopic',
  'ultron.freshFrom',
];

export function collectBackupLocalStorageJson(): string {
  const ls: Record<string, string> = {};
  for (const k of BACKUP_LS_KEYS) {
    try {
      const v = localStorage.getItem(k);
      if (v != null) ls[k] = v;
    } catch {
      /* ignore */
    }
  }
  // Never export raw API keys inside the plain JSON phone link blob.
  if (ls['ultron.phone']) {
    try {
      const parsed = JSON.parse(ls['ultron.phone']) as Record<string, unknown>;
      for (const secretKey of ['key', 'cloudKey', 'nvidia', 'openrouter', 'google', 'claude', 'openai']) {
        delete parsed[secretKey];
      }
      ls['ultron.phone'] = JSON.stringify(parsed);
    } catch {
      /* ignore */
    }
  }
  return JSON.stringify(ls);
}

export async function exportBackup(): Promise<BackupExportResult> {
  return invoke<BackupExportResult>('plugin:ultronvoice|export_backup', {
    localStorageJson: collectBackupLocalStorageJson(),
  });
}

export type BackupImportResult = {
  ok: boolean;
  summary: string;
  localStorageJson: string;
  error?: string;
};

export async function importBackup(json: string): Promise<BackupImportResult> {
  const res = await invoke<BackupImportResult>('plugin:ultronvoice|import_backup', { json });
  if (res.ok && res.localStorageJson) {
    try {
      const parsed = JSON.parse(res.localStorageJson) as Record<string, string>;
      for (const [k, v] of Object.entries(parsed)) {
        if (!BACKUP_LS_KEYS.includes(k) || typeof v !== 'string') continue;
        if (k === 'ultron.phone') {
          try {
            const cur = JSON.parse(localStorage.getItem(k) || '{}') as Record<string, unknown>;
            const incoming = JSON.parse(v) as Record<string, unknown>;
            localStorage.setItem(k, JSON.stringify({ ...cur, ...incoming }));
            continue;
          } catch {
            /* fall through */
          }
        }
        localStorage.setItem(k, v);
      }
    } catch {
      /* ignore */
    }
  }
  return res;
}

export type BriefingConfig = {
  city: string;
  earningsTarget: number;
  includeWeather: boolean;
  includeReminders: boolean;
  includeEarnings: boolean;
  includeNews: boolean;
};

export async function getDailyBriefing(): Promise<string> {
  const r = await invoke<{ text?: string }>('plugin:ultronvoice|daily_briefing_get');
  return r?.text ?? '';
}

export async function getDailyBriefingDual(): Promise<{ text: string; speech: string }> {
  const r = await invoke<{ text?: string; speech?: string }>('plugin:ultronvoice|daily_briefing_get');
  const text = r?.text ?? '';
  return { text, speech: r?.speech || text };
}

export async function getBriefingConfig(): Promise<BriefingConfig> {
  try {
    return await invoke<BriefingConfig>('plugin:ultronvoice|daily_briefing_config_get');
  } catch {
    return { city: 'Kochi', earningsTarget: 1500, includeWeather: true, includeReminders: true, includeEarnings: true, includeNews: true };
  }
}

export async function saveBriefingConfig(cfg: BriefingConfig): Promise<BriefingConfig> {
  return invoke<BriefingConfig>('plugin:ultronvoice|daily_briefing_config_set', cfg);
}

export type ExpenseItem = {
  id: string;
  type?: 'expense' | 'income';
  amount: number;
  category: string;
  date: string;
  note: string;
  ts: number;
  item_canonical?: string;
  item_original?: string;
  qty?: number | null;
  unit?: string;
};
export type ExpenseSummary = {
  month: string;
  total: number;
  incomeTotal?: number;
  balance?: number;
  todayTotal: number;
  todayIncome?: number;
  todayBalance?: number;
  count: number;
  incomeCount?: number;
  categories: Array<{ category: string; total: number }>;
  dailyTotals?: Array<{ date: string; total: number }>;
  dailyIncomeTotals?: Array<{ date: string; total: number }>;
  items: ExpenseItem[];
};

export async function listExpenses(month = ''): Promise<ExpenseSummary> {
  return invoke<ExpenseSummary>('plugin:ultronvoice|expenses_list', { month });
}

export async function getExpenseSpokenSummary(month = ''): Promise<string> {
  try {
    const r = await invoke<{ text?: string }>('plugin:ultronvoice|expense_spoken_summary', { month });
    return r?.text ?? '';
  } catch {
    return '';
  }
}

export async function getExpenseSpokenSummaryDual(month = ''): Promise<{ text: string; speech: string }> {
  try {
    const r = await invoke<{ text?: string; speech?: string }>('plugin:ultronvoice|expense_spoken_summary', { month });
    const text = r?.text ?? '';
    return { text, speech: r?.speech || text };
  } catch {
    return { text: '', speech: '' };
  }
}

export async function getOverlayStatus(): Promise<{ granted: boolean }> {
  try {
    return await invoke<{ granted: boolean }>('plugin:ultronvoice|overlay_status');
  } catch {
    return { granted: false };
  }
}

export async function openAppInfoSettings(): Promise<void> {
  await invoke('plugin:ultronvoice|open_app_info');
}

export type PendingReminderItem = {
  id: number;
  at: number;
  dateTime: string;
  task: string;
  mode: 'reminder' | 'wakeup';
};

export async function listPendingReminders(): Promise<PendingReminderItem[]> {
  try {
    const r = await invoke<{ itemsJson?: string }>('plugin:ultronvoice|reminders_list');
    if (!r?.itemsJson) return [];
    const parsed = JSON.parse(r.itemsJson) as unknown;
    return Array.isArray(parsed) ? (parsed as PendingReminderItem[]) : [];
  } catch {
    return [];
  }
}

export async function cancelPendingReminder(id: number): Promise<boolean> {
  try {
    const r = await invoke<{ ok?: boolean }>('plugin:ultronvoice|reminders_cancel', { id });
    return !!r?.ok;
  } catch {
    return false;
  }
}

export async function addExpense(amount: number, category: string, note: string, date = '', type?: 'expense' | 'income'): Promise<{ ok: boolean; id: string; category: string; type?: string }> {
  const payload: Record<string, unknown> = { amount, category, note, date };
  if (type) payload.type = type;
  return invoke<{ ok: boolean; id: string; category: string; type?: string }>('plugin:ultronvoice|expenses_add', payload);
}

export async function updateExpense(
  id: string,
  amount: number,
  category: string,
  note: string,
  date: string,
  qty?: number | null,
  ts?: number,
  type?: 'expense' | 'income',
): Promise<{ ok: boolean }> {
  const payload: Record<string, unknown> = { id, amount, category, note, date };
  if (typeof qty === 'number' && Number.isFinite(qty) && qty >= 0) payload.qty = qty;
  if (typeof ts === 'number' && Number.isFinite(ts) && ts > 0) payload.ts = Math.round(ts);
  if (type) payload.type = type;
  return invoke<{ ok: boolean }>('plugin:ultronvoice|expenses_update', payload);
}

export async function deleteExpense(id: string): Promise<{ ok: boolean }> {
  return invoke<{ ok: boolean }>('plugin:ultronvoice|expenses_delete', { id });
}

export async function clearExpenses(): Promise<{ ok: boolean; deleted: number }> {
  return invoke<{ ok: boolean; deleted: number }>('plugin:ultronvoice|expenses_clear', {});
}

export type ExpenseRateItem = {
  key: string;
  name: string;
  rate: number;
};

const DEFAULT_EXPENSE_RATES: ExpenseRateItem[] = [
  { key: 'chaya', name: 'Chaya', rate: 12 },
  { key: 'cigarette', name: 'Cigarette', rate: 13 },
  { key: 'cold boost', name: 'Cold Boost', rate: 50 },
];

export async function getExpenseRates(): Promise<ExpenseRateItem[]> {
  try {
    const r = await invoke<{ rates?: ExpenseRateItem[] | string }>('plugin:ultronvoice|expense_rates_get', {});
    const raw = typeof r?.rates === 'string' ? JSON.parse(r.rates) : r?.rates;
    if (Array.isArray(raw)) {
      return raw
        .filter((x): x is ExpenseRateItem => !!x && typeof x.name === 'string' && Number.isFinite(Number(x.rate)))
        .map((x) => ({ key: String(x.key || x.name).toLowerCase(), name: String(x.name), rate: Number(x.rate) }));
    }
    return DEFAULT_EXPENSE_RATES;
  } catch {
    return DEFAULT_EXPENSE_RATES;
  }
}

export async function setExpenseRates(rates: ExpenseRateItem[]): Promise<ExpenseRateItem[]> {
  try {
    const r = await invoke<{ ok?: boolean; rates?: ExpenseRateItem[] | string }>('plugin:ultronvoice|expense_rates_set', {
      ratesJson: JSON.stringify(rates),
    });
    const raw = typeof r?.rates === 'string' ? JSON.parse(r.rates) : r?.rates;
    if (Array.isArray(raw)) {
      return raw.map((x) => ({ key: String(x.key || x.name).toLowerCase(), name: String(x.name), rate: Number(x.rate) }));
    }
    return rates;
  } catch {
    return rates;
  }
}

export type AccountBalanceHistoryItem = {
  type: 'set' | 'add';
  amount: number;
  prev_balance: number;
  new_balance: number;
  ts: number;
  raw?: string;
};

export type AccountBalanceState = {
  hasBalance: boolean;
  balance: number;
  ts: number;
  history: AccountBalanceHistoryItem[];
};

export async function getAccountBalance(): Promise<AccountBalanceState> {
  try {
    const r = await invoke<Partial<AccountBalanceState>>('plugin:ultronvoice|account_balance_get', {});
    return {
      hasBalance: !!r?.hasBalance,
      balance: Number(r?.balance ?? 0),
      ts: Number(r?.ts ?? 0),
      history: Array.isArray(r?.history) ? r.history : [],
    };
  } catch {
    return { hasBalance: false, balance: 0, ts: 0, history: [] };
  }
}

export async function setAccountBalance(amount: number, mode: 'set' | 'add' = 'set'): Promise<AccountBalanceState> {
  const r = await invoke<Partial<AccountBalanceState>>('plugin:ultronvoice|account_balance_set', { amount, mode });
  return {
    hasBalance: !!r?.hasBalance,
    balance: Number(r?.balance ?? amount),
    ts: Number(r?.ts ?? Date.now()),
    history: Array.isArray(r?.history) ? r.history : [],
  };
}

export type DebtDirection = 'kodukkanund' | 'tharanund';

export type DebtItem = {
  id: string;
  person: string;
  direction: DebtDirection;
  amount: number;
  remaining: number;
  note: string;
  created_at: number;
  settled_at: number | null;
  settled: boolean;
};

export type DebtSummary = {
  debts: DebtItem[];
  totalKodukkanund: number;
  totalTharanund: number;
  net: number;
  activeCount: number;
  settledCount: number;
};

const EMPTY_DEBTS: DebtSummary = {
  debts: [],
  totalKodukkanund: 0,
  totalTharanund: 0,
  net: 0,
  activeCount: 0,
  settledCount: 0,
};

function normDebtSummary(r: Partial<DebtSummary> | null | undefined): DebtSummary {
  if (!r) return EMPTY_DEBTS;
  return {
    debts: Array.isArray(r.debts) ? r.debts : [],
    totalKodukkanund: Number(r.totalKodukkanund ?? 0),
    totalTharanund: Number(r.totalTharanund ?? 0),
    net: Number(r.net ?? 0),
    activeCount: Number(r.activeCount ?? 0),
    settledCount: Number(r.settledCount ?? 0),
  };
}

export async function listDebts(): Promise<DebtSummary> {
  try {
    const r = await invoke<Partial<DebtSummary>>('plugin:ultronvoice|debts_list', {});
    return normDebtSummary(r);
  } catch {
    return EMPTY_DEBTS;
  }
}

export async function addDebt(person: string, direction: DebtDirection, amount: number, note = ''): Promise<DebtSummary> {
  const r = await invoke<Partial<DebtSummary>>('plugin:ultronvoice|debts_add', { person, direction, amount, note });
  return normDebtSummary(r);
}

export async function updateDebt(params: {
  id: string;
  person?: string;
  direction?: DebtDirection;
  amount?: number;
  remaining?: number;
  note?: string;
  settled?: boolean;
}): Promise<DebtSummary> {
  const r = await invoke<Partial<DebtSummary>>('plugin:ultronvoice|debts_update', {
    ...params,
    settled: params.settled === undefined ? '' : params.settled ? 'true' : 'false',
  });
  return normDebtSummary(r);
}

export async function settleDebt(id: string): Promise<DebtSummary> {
  const r = await invoke<Partial<DebtSummary>>('plugin:ultronvoice|debts_settle', { id });
  return normDebtSummary(r);
}

export async function deleteDebt(id: string): Promise<DebtSummary> {
  const r = await invoke<Partial<DebtSummary>>('plugin:ultronvoice|debts_delete', { id });
  return normDebtSummary(r);
}

export type NotifReaderConfig = {
  permissionGranted: boolean;
  enabled: boolean;
  readWhatsApp: boolean;
  readCalls: boolean;
  readSms: boolean;
  muteDuringCall: boolean;
  perApp?: Record<string, boolean>;
};

export async function getNotifReaderStatus(): Promise<NotifReaderConfig> {
  try {
    return await invoke<NotifReaderConfig>('plugin:ultronvoice|notif_reader_status');
  } catch {
    return { permissionGranted: false, enabled: false, readWhatsApp: true, readCalls: true, readSms: false, muteDuringCall: true };
  }
}

export async function openNotifReaderSettings(): Promise<void> {
  await invoke('plugin:ultronvoice|notif_reader_open_settings');
}

export async function saveNotifReaderConfig(cfg: Omit<NotifReaderConfig, 'permissionGranted' | 'perApp'> & { perAppJson?: string }): Promise<NotifReaderConfig> {
  return invoke<NotifReaderConfig>('plugin:ultronvoice|notif_reader_set_config', cfg);
}

export type OfflineAlarmStatus = {
  ready: boolean;
  error: string;
  androidSdk: number;
  micPermission: boolean;
  onDeviceAvailable: boolean;
  activeLang: string;
  hasEnInstalled: boolean;
  hasEnInInstalled: boolean;
  hasEnUsInstalled: boolean;
  installedLanguages: string[];
  pendingLanguages: string[];
  supportedLanguages: string[];
  ttsMlOfflineReady: boolean;
  ttsMlVoiceName: string;
  lastRecognizerError: string;
  recentLog: string;
};

export async function getOfflineAlarmStatus(): Promise<OfflineAlarmStatus> {
  try {
    return await invoke<OfflineAlarmStatus>('plugin:ultronvoice|offline_alarm_status');
  } catch (e) {
    return {
      ready: false,
      error: e instanceof Error ? e.message : String(e),
      androidSdk: 0,
      micPermission: false,
      onDeviceAvailable: false,
      activeLang: 'en-IN',
      hasEnInstalled: false,
      hasEnInInstalled: false,
      hasEnUsInstalled: false,
      installedLanguages: [],
      pendingLanguages: [],
      supportedLanguages: [],
      ttsMlOfflineReady: false,
      ttsMlVoiceName: '',
      lastRecognizerError: '',
      recentLog: '',
    };
  }
}

export type TimerStatus = {
  active: boolean;
  id: number;
  endAtMs: number;
  durationSec: number;
  remainingSec: number;
  label: string;
};

export async function getTimerStatus(): Promise<TimerStatus> {
  try {
    return await invoke<TimerStatus>('plugin:ultronvoice|timer_status');
  } catch {
    return { active: false, id: 0, endAtMs: 0, durationSec: 0, remainingSec: 0, label: '' };
  }
}

export async function cancelTimer(): Promise<boolean> {
  try {
    const r = await invoke<{ ok?: boolean }>('plugin:ultronvoice|timer_cancel');
    return !!r?.ok;
  } catch {
    return false;
  }
}

/** The text of a QR code in the camera's picture, or ''. Only the middle square is read. */
export async function readQr(v: HTMLVideoElement): Promise<string> {
  const side = Math.min(v.videoWidth, v.videoHeight);
  if (!side) return '';
  const n = Math.min(side, 720);
  const c = document.createElement('canvas');
  c.width = c.height = n;
  const g = c.getContext('2d', { willReadFrequently: true })!;
  g.drawImage(v, (v.videoWidth - side) / 2, (v.videoHeight - side) / 2, side, side, 0, 0, n, n);
  const px = g.getImageData(0, 0, n, n).data;
  let gray = '';
  for (let i = 0; i < px.length; i += 4) gray += String.fromCharCode((px[i] * 77 + px[i + 1] * 150 + px[i + 2] * 29) >> 8);
  const r = await invoke<{ text?: string }>('plugin:ultronvoice|qr', { gray: btoa(gray), width: n });
  return r?.text ?? '';
}

// ------------------------------------------------------------------- cameras
export type Cam = 'back' | 'front' | 'both';

/** "open the front camera", "use both cameras", "flip the camera", "exit vision": which one, or null. */
export function cameraCommand(said: string, now: Cam): Cam | 'on' | 'off' | null {
  const s = said
    .toLowerCase()
    .replace(/[^a-z ]/g, ' ')
    .replace(/\b(ultron|please|the|my|to|mode|now)\b/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  if (/^(exit|close|stop|end|turn off) (vision|cameras?)$/.test(s)) return 'off';
  if (/^(flip|switch|change) cameras?$/.test(s)) return now === 'back' ? 'front' : 'back';
  const m = s.match(/^(?:(?:open|start|turn on|switch|use|show) )?(back|rear|front|selfie|both|dual) cameras?$/);
  if (m) return /front|selfie/.test(m[1]) ? 'front' : /both|dual/.test(m[1]) ? 'both' : 'back';
  return /^((open|start|turn on) (vision|camera)|vision)$/.test(s) ? 'on' : null;
}

type Msg = { role: string; content: string };
/** Standalone phone: put the camera picture into the last question (OpenAI image format). */
export function withImage(messages: Msg[], image: string | null): object[] {
  if (!image || !messages.length) return messages;
  const last = messages[messages.length - 1];
  const text =
    `${last.content}\n\n(This picture is what my phone camera sees right now. Answer from it. Name things exactly, ` +
    'read any text, and say so if you cannot tell. If two pictures are side by side, they are my back and front cameras.)';
  return [...messages.slice(0, -1), { role: last.role, content: [{ type: 'text', text }, { type: 'image_url', image_url: { url: image } }] }];
}

/** A camera that has just opened sends black pictures first. */
export function isBlack(px: Uint8ClampedArray): boolean {
  for (let i = 0; i < px.length; i += 4) if (px[i] + px[i + 1] + px[i + 2] > 36) return false;
  return true;
}

/** What the phone draws: the humanoid only once it can be seen, and never over the camera's buttons. */
export const shownLook = (look: 'orb' | 'humanoid', ready: boolean, camera: boolean): 'orb' | 'humanoid' =>
  look === 'humanoid' && ready && !camera ? 'humanoid' : 'orb';
