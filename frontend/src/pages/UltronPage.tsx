import { useCallback, useEffect, useRef, useState } from 'react';
import type React from 'react';
import { useNavigate } from 'react-router';
import { ArrowLeft, Bell, ChevronDown, ChevronRight, Cpu, Crosshair, Download, Eye, HardDrive, Heart, History, Info, LayoutGrid, MessageSquare, Mic, MicOff, Palette, Send, Settings2, Square, Sun, User, Volume2, Wallet, X } from 'lucide-react';
import { authHeaders, synthesizeSpeech, transcribeAudio } from '../lib/api';
import { cameraCommand, cancelTimer, checkLink, checkPrivateUpdate, clearConversationContext, clearLocalActivityLog, consumeLockedChat, fetchHistory, getAppInfo, getBackupStatus, getBatteryStatus, getBriefingConfig, getConversationContext, getDailyBriefingDual, getExpenseSpokenSummaryDual, getLocalActivityLog, getLongTermMemoryPrompt, getNotifReaderStatus, getTimerStatus, getWakeStatus, hub, isSynced, launchMedia, listPendingReminders, listenOnceDetailed, loadLink, logTurn, onPhone, planMediaCommand, recordConversationTurn, requestExactAlarmPermission, requestIgnoreBatteryOptimization, requestOverlayPermission, resumeWakeWord, routeLocalCommand, runDailyAutoBackup, saveLink, setWakeSensitivity, shownLook, speakNative, startWakeWord, stopNative, stopWakeWord, type Cam, type LocalActivityEntry, type PhoneLink, type WakeSensitivityLevel, type WakeStatus } from '../lib/phone';
import { drawSphere, fire, makeMesh } from '../lib/neuralSphere';
import { isBargeIn, isPastEcho } from '../lib/echo';
import { checkNoAudio, checkOwnerPcm, ignoredNote, isIgnoredNote, isOwnerBlob, type Verdict } from '../lib/voiceCheck';
import { monthStats } from '../lib/supportStats';
import { shouldAutoStartMic, transcriptStandbyHint } from '../lib/handsFree';
import { resolveHeardCommand } from '../lib/wakeWord';
import { useSupporter } from '../lib/early';
import { checkKey, saveKey } from '../lib/license';
import { NeuralOrb } from '../lib/neuralOrb';
import { UltronTour, VOICE } from '../components/UltronTour';
import { PhoneHud, useBack, type Sheet } from '../components/PhoneHud';
import { WakeCalibration } from '../components/WakeCalibration';
import { AppUpdateBackup } from '../components/AppUpdateBackup';
import { ExpensePage } from '../components/ExpensePage';
import { ExpensesModal } from '../components/ExpensesModal';
import { PhoneExtrasSettings } from '../components/PhoneExtrasSettings';
import { LinkQr, PhoneLinkSettings, PhoneScan } from '../components/PhoneLink';
import { PhoneSetup, type SetupStep } from '../components/PhoneSetup';
import { answer, cloudNames, forgetPcKeys, gemmaState, pcKeys, routes as phoneRoutes, warmGemma, why } from '../lib/brain';
import { hydrateVault } from '../lib/vault';
import { parseCommand, runCommand } from '../lib/commands';
import { fly, pilotState } from '../lib/pilot';
import { fetchFactsResult, getLastLookup, memoryCommand, memoryNote, wants } from '../lib/skills';
import { extractPartialDisplay, hasMalayalamScript, isMalayalamOrManglish, parseDualReply, toDisplayMalayalam, toSpeechMalayalam } from '../lib/manglish';
import { PhoneVision } from '../components/PhoneVision';
import { IN_APP, VisionMode, visionFrame } from '../components/VisionMode';
import { OrbParams, demoFrame, resolveOrbState, splitStatusFrames, type Effort, type OrbEvent, type OrbState } from '../lib/orbStates';

/**
 * Ultron voice mode — a holographic HUD around a reactive core.
 * Loop: listen (browser VAD) -> transcribe -> stream reply (OmniRoute cloud
 * combo, local model as backup) -> speak sentence by sentence -> listen.
 * Rings are SVG rotated by CSS (GPU, crisp at any DPI); the core is the v3
 * neural orb (WebGL, lib/neuralOrb.ts), with the classic canvas web as fallback.
 */

const REPO = 'github.com/codeWithNitish01/OpenUltron';
// Tips: UPI in India, USDT (ERC-20) everywhere else. The UPI QR only, not its ID (a phone number).
const USDT = '0x0FCC9898c5b9a3AC2961a05bAcd983405F3Bc584';
const CUPS = ['coffee', 'chai', 'tea', 'café', 'Kaffee', 'té', 'चाय']; // one cup, every language

type Phase = 'idle' | 'listening' | 'thinking' | 'speaking';
type Look = 'orb' | 'humanoid';
type Line = { role: 'user' | 'ultron' | 'system'; text: string; meta?: string };

const ACCENTS = {
  ultron: { label: 'Ultron red', c: '#ff2a1f' },
  neon: { label: 'Neon blue', c: '#2f9bff' },
  arc: { label: 'Arc cyan', c: '#3ee6ff' },
  crimson: { label: 'Crimson', c: '#ff4d5e' },
  gold: { label: 'Gold', c: '#ffc247' },
  emerald: { label: 'Emerald', c: '#3dffa8' },
  violet: { label: 'Violet', c: '#b388ff' },
} as const;
type Accent = keyof typeof ACCENTS;

const KOKORO_VOICES = [
  ['bm_george', 'George — British male'],
  ['bm_lewis', 'Lewis — British male'],
  ['bf_emma', 'Emma — British female'],
  ['bf_isabella', 'Isabella — British female'],
  ['am_adam', 'Adam — American male'],
  ['am_michael', 'Michael — American male'],
  ['af_heart', 'Heart — American female'],
  ['af_bella', 'Bella — American female'],
] as const;

type Settings = {
  accent: Accent;
  ears: 'browser' | 'whisper'; // browser = Edge/Chrome cloud recognition, live + fast
  lang: 'ml-IN' | 'auto' | 'en-IN' | 'en-GB' | 'en-US' | 'hi-IN' | 'pt-BR';
  engine: 'ultron' | 'browser' | 'kokoro';
  browserVoice: string; // '' = best British voice available
  kokoroVoice: string;
  rate: number;
  model: 'ultron-free' | 'qwen3.5:2b';
  replyStyle: 'short' | 'detailed';
  callMe: string;
  creator: string; // used only on this PC, never sent to the cloud model
  autoListen: boolean; // start listening automatically without pressing Space
  wakeWord: boolean;
  wakeSensitivity: WakeSensitivityLevel;
  debugLogs: boolean;
  sensitivity: number; // 1 (noisy room) .. 5 (quiet room)
  pauseMs: number; // silence that ends your sentence
  bargeIn: boolean; // talking while Ultron speaks interrupts it
  orb: 'neural' | 'classic'; // neural = v3 particle orb (WebGL), classic = filament web
};

const DEFAULTS: Settings = {
  accent: 'ultron',
  ears: 'browser',
  lang: 'ml-IN',
  engine: 'ultron',
  browserVoice: '',
  kokoroVoice: 'bm_george',
  rate: 1.05,
  model: 'ultron-free',
  replyStyle: 'short',
  callMe: 'sir',
  creator: '',
  autoListen: false,
  wakeWord: false,
  wakeSensitivity: 'medium',
  debugLogs: false,
  sensitivity: 3,
  pauseMs: 1600,
  bargeIn: true,
  orb: 'neural',
};

const LOCAL_MODEL = 'qwen3.5:2b';
const ONSET_MS = 120;
const MAX_UTTERANCE_MS = 20000;
const IDLE_RECORDER_RESET_MS = 12000;
const HISTORY_LIMIT = 10;
const TOPIC_KEY = 'ultron.currentTopic';
const FRESH_KEY = 'ultron.freshFrom'; // history before this (unix s) isn't sent to the model
const NEW_CHAT = /^\W*(ultron\W+)?(start (a )?)?(new|fresh) (conversation|chat)\W*$|^\W*(ultron\W+)?forget (this|our) (conversation|chat)\W*$/i;
const FOLLOW_UP_RE =
  /^(?:(?:hey|ok|okay|ultron|friday|vision|jarvis)[\s,.!?-]*)*(?:venam|veno|വേണം|kurach\w*\s*(?:kood\w*|kud\w*)?(?:\s*(?:para\w*|parayu\w*))?|kooduthal(?:\s*(?:para\w*|parayu\w*|vivar\w*|venam))?|continue(?:\s+(?:please|pls|it|that|this|story))?|go\s+on|keep\s+going|tell\s+(?:me\s+)?more|more(?:\s+(?:details?|info|about\s+(?:it|that|this)))?|elaborate(?:\s+(?:more|on\s+(?:it|that)))?|explain\s+more|next|what\s+else|and\s+then|athu\s*entha\w*|athentha\w*|ath\s*entha\w*|athu\s*kurich\w*|pinne(?:\s+(?:entha\w*|para\w*|parayu\w*|enthokke\w*))?|ini(?:\s+(?:entha\w*|para\w*|parayu\w*|enthokke\w*))?|aduthath\w*|baaki(?:\s*(?:para\w*|parayu\w*))?|കുറച്ചു\s*കൂടെ(?:\s*പറ\S*)?|കുറച്ചുകൂടെ(?:\s*പറ\S*)?|കുറച്ച്\s*കൂടി(?:\s*പറ\S*)?|കൂടുതൽ(?:\s*(?:പറ\S*|വേണം))?|തുടരൂ|തുടര്|പിന്നെ(?:\s*(?:പറ\S*|എന്താ\S*))?|അത്\s*എന്താ\S*|അതെന്താ\S*|ഇനി\s*പറ\S*|അടുത്തത്|ബാക്കി\s*പറ\S*|വിശദമായി\s*പറ\S*)[\s,.!?;:।]*$/i;
const DETAILED_REQUEST_RE =
  /\b(?:explain|venam|kurach\w*\s*k(?:oo|u)d\w*|details?\s*(?:para\w*|parayu\w*|please|pls)?|in\s+detail|kooduthal(?:\s*(?:para\w*|parayu\w*|vivar\w*))?|visadh\w*|elaborate|continue|tell\s+(?:me\s+)?more|more\s+details?|go\s+on|pinne|baaki\s*para\w*)\b|വേണം|കുറച്ചു\s*കൂടെ|കുറച്ചുകൂടെ|കുറച്ച്\s*കൂടി|വിശദമായി|കൂടുതൽ|തുടരൂ|ബാക്കി\s*പറ/i;
const LATEST_QUERY_RE =
  /\b(?:trailer|teaser|latest|puthiya|new\s+movie|new\s+film|upcoming|padathinte|release\s*date|release|news|vartha|varthakal|updates?|traffic|kochi|ernakulam|currently|today'?s|innathe|who\s+won|live\s+score|gold\s+rate|petrol\s+price|diesel\s+price|fuel\s+price|stock\s+price|exchange\s+rate)\b|ട്രെയിലർ|ടീസർ|പുതിയ|വാർത്ത|വാർത്തകൾ|റിലീസ്|ഏത്\s*പട|ഏതാ\s*പട|കൊച്ചി|ട്രാഫിക്|ഇന്നത്തെ/iu;
const WEATHER_QUERY_RE =
  /\b(?:weather|forecast|temperature|humidity|rain|mazha|kalavastha|kalam)\b|കാലാവസ്ഥ|മഴ|താപനില|കാറ്റ്/iu;
const NEWS_QUERY_RE =
  /\b(?:news|headlines|vartha|varthakal|kerala\s+news|latest\s+news|latest\s+updates?|updates?|kochi\s+(?:news|updates?|vartha\w*|traffic|weather)|ernakulam\s+news|traffic|briefing|good\s+morning|suprabhatham)\b|വാർത്ത|വാർത്തകൾ|ബ്രീഫിംഗ്|സുപ്രഭാതം|ട്രാഫിക്/iu;
const SHORT_COMMAND_RE =
  /\b(?:time|samayam|mani|alarm|reminder|ormippik\w*|call|dial|phone|battery|charge|date|theeyathi|volume|brightness|torch|flashlight)\b|സമയം|മണി|അലാം|റിമൈൻഡ|ഓർമ്മിപ്പ|ബാറ്ററി|തീയതി/i;
const FOLLOW_UP_MS = 30000; // wake word needed again after 30 s of quiet
// Saying just one of these while Ultron talks stops it, with no reply.
const LEARN_VOICE = /\b(learn|train on|record|set up|remember) my voice\b/i;
const STOP_WORDS = /^\s*(ok(ay)?\s+)?((ultron|ultron)\s+)?(stop|wait|hold on|enough|shut up|quiet|ruko|bas|chup)\b[\s.!,]*(ultron|ultron|please)?[\s.!]*$/i;
const THRESHOLDS = [0.035, 0.026, 0.018, 0.012, 0.008];

function isFollowUpText(text: string): boolean {
  return FOLLOW_UP_RE.test(text.trim());
}

function isDetailedRequestText(text: string): boolean {
  const clean = text.trim();
  return DETAILED_REQUEST_RE.test(clean) || isFollowUpText(clean);
}

function isLatestNewsOrTrailerText(text: string): boolean {
  return LATEST_QUERY_RE.test(text.trim());
}

function isWeatherQueryText(text: string): boolean {
  return WEATHER_QUERY_RE.test(text.trim());
}

function isNewsQueryText(text: string): boolean {
  return NEWS_QUERY_RE.test(text.trim());
}

function isShortCommandText(text: string): boolean {
  return SHORT_COMMAND_RE.test(text.trim());
}

function extractTopicText(raw: string): string {
  const clean = raw
    .trim()
    .replace(/^(?:(?:hey|ok|okay)\s+)?(?:ultron|friday|vision|jarvis)[\s,.!?-]*/i, '')
    .replace(/[\s,.!?;:।]+$/, '')
    .trim();
  if (clean.length < 3 || isFollowUpText(clean) || isShortCommandText(clean)) return '';
  const stripped = clean
    .replace(/^(?:tell\s+me\s+about|explain\s+about|explain|describe|talk\s+about|what\s+(?:is|are|was|were)|who\s+(?:is|are|was)|give\s+me\s+(?:details|info)\s+(?:on|about))\s+/i, '')
    .replace(/\s+(?:ne|ne\s*kurich\w*|kurich\w*|kurichu|patty|patti|enti|entha\w*|etha\w*|aara\w*|parayu\w*|parayamo|para|detail\w*|explain|please|pls|കുറിച്ച്|കുറിച്ചു|പറ്റി|പറയൂ|പറയാമോ|പറ|എന്താണ്|എന്താ|ആരാണ്|ആര്)(?:\s+(?:parayu\w*|parayamo|para|please|pls|പറയൂ|പറ))*$/i, '')
    .replace(/[\s,.!?;:।]+$/, '')
    .trim();
  return (stripped.length >= 2 ? stripped : clean).slice(0, 80).trim();
}

function buildTopicNote(topic: string, userText: string): string {
  if (!topic) return '';
  const base = ` Current topic: "${topic}" (keep this topic until the user switches to a different topic).`;
  if (isFollowUpText(userText)) {
    return (
      base +
      ` The user's message is a direct follow-up continuing "${topic}".` +
      ` Immediately continue with more story, facts, background, and examples about "${topic}" from where your previous answer stopped.` +
      ` NEVER ask "what do you want to know" or ask for clarification.`
    );
  }
  return base;
}

type Ring = { buf: Float32Array; pos: number; rate: number; stop: () => void };

/** Ask the server whether samples [from, to) of the ring are the owner talking.
 * Raw 16-bit PCM, no encoding: the check takes ~0.3 s. Fails open. Short clips go
 * to the server too: it refuses them while a yes is pending. */
async function isOwnerVoice(ring: Ring, from: number, to: number): Promise<Verdict> {
  const n = Math.min(Math.max(0, Math.floor(to - from)), ring.buf.length);
  const pcm = new Int16Array(n);
  for (let i = 0; i < n; i++) {
    const v = ring.buf[(Math.floor(from) + i) % ring.buf.length];
    pcm[i] = Math.max(-1, Math.min(1, v)) * 32767;
  }
  return checkOwnerPcm(pcm, ring.rate);
}

function loadSettings(): Settings {
  try {
    const saved = JSON.parse(localStorage.getItem('ultron.settings') || '{}');
    // Ultron -> Ultron: move old saved settings onto Ultron's voice and colour once.
    if (saved.ultron !== 2) Object.assign(saved, { ultron: 2, engine: 'ultron', accent: 'ultron' });
    // An older build saved the humanoid as an orb style; it is a separate look now.
    if (saved.orb !== 'neural' && saved.orb !== 'classic') delete saved.orb;
    return { ...DEFAULTS, ...saved };
  } catch {
    return DEFAULTS;
  }
}

/** brief: for Gemma on the phone, which reads its rules slowly and has no PC setup to explain. */
function systemPrompt(
  s: Settings,
  brief = false,
  topicNote = '',
  shortCmd = false,
  wantsDetailed = false,
  isLatestQuery = false,
  isLongUpdate = false,
  isWeatherQuery = false,
  isNewsQuery = false,
): string {
  const length = isLongUpdate || isNewsQuery || isWeatherQuery
    ? 'Give a FULL, complete update in one turn with NO 2-3 line limit (override any short/detailed reply setting). Never ask "kooduthal veno?", "humidity venamo?", or stop early to ask permission.'
    : shortCmd
      ? 'This is a quick command, so reply briefly in 1 to 2 short spoken sentences.'
      : wantsDetailed
        ? 'The user explicitly asked for details/explanation, so give a detailed, engaging spoken answer in 6 to 10 sentences covering story, key facts, and examples.'
        : 'Give the direct main answer FIRST in 2 to 3 short lines only. No background, no old history, and no extra topics.';
  const newsRule = isNewsQuery
    ? ' NEWS FORMAT: Summarize ONLY the fetched headlines below as raw JSON {"display":"<short clear proper Malayalam script>","speech":"<same text in proper Malayalam script with numbers/dates as Malayalam words if helpful>"}. English names like Kochi Update/Ultron/app names may stay in English. Include source and date where shown. NEVER tell the user to check Manorama, Indian Express, Mathrubhumi, or any website. NEVER end with "കൂടുതൽ വേണോ?".'
    : '';
  const weatherRule = isWeatherQuery
    ? ' WEATHER FORMAT: Include temperature, feels-like, humidity, rain chance, wind speed, and today forecast together in one reply inside raw JSON {"display":"<proper Malayalam script>","speech":"<same text in proper Malayalam script with numbers as Malayalam words if helpful>"}. NEVER ask "ഹ്യുമിഡിറ്റി വേണോ?".'
    : '';
  const latestRule = isLatestQuery && !isNewsQuery
    ? ' For latest news/trailers/releases/current questions: answer ONLY from the web search results provided below as raw JSON {"display":"<proper Malayalam script if Malayalam/Manglish, else English>","speech":"<same text in proper Malayalam script with numbers/dates as Malayalam words if Malayalam/Manglish, else English>"} with exact name and date. NEVER tell the user to check Manorama, Indian Express, or any website. If not found, return {"display":"ന്യൂസ് കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?","speech":"ന്യൂസ് കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?"}.'
    : '';
  const styleRules =
    (isLongUpdate || isNewsQuery || isWeatherQuery
      ? 'Finish cleanly after giving the full update; do NOT end with "കൂടുതൽ വേണോ?" or generic questions. '
      : 'STOP IMMEDIATELY after answering what the user asked. Do NOT end with unnecessary follow-up questions or offers (bad example: user asks gas remedy -> NEVER ask "എന്നാൽ കുറച്ച് ജീരക വെള്ളം കുടിക്കട്ടെ?"; just state the remedy and stop). ') +
    'Never ask permission for things the user themselves must do (drink water, eat, rest, sleep, go somewhere). ' +
    'Ask a follow-up question ONLY if (a) required information is missing and the answer is impossible without it, OR (b) it is an action the app itself can execute next (play Kochi update/media, set reminder) and confirmation is needed. ' +
    'MONEY RULE: Never say you cannot record or track expenses or income, and never call them native-only. If the user mentions a money amount and it was not already handled, ask "Kittiyathano chilavaayathano?" — never refuse recording or guess saved totals. ' +
    'Do NOT add extra tips, lists of home remedies, or motivational lines unless the user explicitly asks "വേറെ എന്തെങ്കിലും ഉണ്ടോ?" or "vere enthenkilum undo?". ' +
    'HEALTH QUESTIONS: Give a simple general suggestion in 1 to 2 short lines only; if pain is severe or repeated, briefly say to see a doctor ("ഡോക്ടറെ കാണാൻ"). No long lecture and no follow-up question. ' +
    'NEVER tell the user to check Manorama, Indian Express, Mathrubhumi, Google, or any website for updates — answer strictly from the fetched data provided. ' +
    'Never claim to set or confirm an alarm, wake-up call, reminder, or timer (NEVER say "അലാം set ചെയ്തു", "വിളിക്കാം", "ഓർമ്മിപ്പിക്കാം", "set cheyyaam", "cheyyatte?", or "set ആയി") — only the native AlarmManager scheduler does that after scheduling succeeds. ' +
    'Never treat wake-up / persistent alarm requests (like "വിളിച്ചു കൊണ്ടിരിക്കണം", "reply tharunnathu vare vilikku", "ഞാൻ എഴുന്നേൽക്കുന്നത് വരെ", "ഉറങ്ങാൻ പോവാതെ വിളിക്കണം") as phone calls and never reply "phone call cheyyan kazhiyilla" for them. ' +
    'Never say "നോക്കാം" or "പറ്റും" or claim you already opened, played, or loaded a YouTube/Spotify video (like "പ്ലേ ചെയ്തു" or "വീഡിയോ ലോഡ് ആയി") — only the native launcher executes and verifies apps. ' +
    'Never use markdown, lists, code blocks, or emoji inside either field. ';
  if (s.lang === 'ml-IN' || s.lang === 'auto') {
    return (
      'You are Ultron, a friendly, sharp personal AI assistant speaking out loud. ' +
      'STRICT DUAL OUTPUT JSON RULE: ALWAYS reply with a single raw JSON object and NO markdown fences, NO extra text outside the braces: ' +
      '{"display":"<screen text>","speech":"<TTS text>"}. ' +
      '1) For Malayalam OR Manglish user input (even if the user types in Manglish/Latin letters), understand it naturally and write BOTH "display" and "speech" in proper Malayalam script (ml-IN, e.g. "ഇന്നത്തെ Kochi Update ഇതാണ്..."). "display" and "speech" can be the same Malayalam script text. ' +
      '2) English words like Kochi Update, Ultron, and app names (YouTube, Spotify, WhatsApp) can stay in English where natural. ' +
      '3) In "speech", write numbers, times, dates, temperatures, percentages, and prices as Malayalam words where helpful for accurate pronunciation. ' +
      'If the user speaks pure English, put natural conversational English in both "display" and "speech". ' +
      'Always address the user casually like a friend using "നീ" — NEVER use formal "താങ്കൾ" or "നിങ്ങൾ". ' +
      `${length} ${styleRules}${newsRule}${weatherRule}${latestRule}` +
      (brief ? 'Keep the phrasing direct and easy to read aloud. ' : '') +
      topicNote +
      ` The current time is ${new Date().toLocaleString()}.`
    );
  }
  const language =
    s.lang === 'pt-BR'
      ? 'Always reply in Brazilian Portuguese, whatever language the request is in. Address the user as "senhor".'
      : s.lang === 'hi-IN'
      ? 'Reply in simple spoken Hindi written in Devanagari script (keep English tech words in Latin letters).'
      : // Hindi in Latin letters ("haan sir") goes to the English voice and comes out mangled.
        'Reply in English. If the user speaks Hindi or Hinglish, reply in simple Hindi written in Devanagari script ' +
        '(keep English tech words in Latin letters). Never write Hindi words in Latin letters: the voice cannot say them.';
  if (brief)
    return (
      'You are Ultron, a calm, precise personal AI assistant speaking out loud. ' +
      'Asked who you are or who made you, say exactly: I am Ultron, an Artificial Intelligence created by your creator. Never call yourself Gemma. ' +
      `${s.lang === 'hi-IN' ? language : 'Reply in English, or in Devanagari if the user speaks Hindi.'} ${length} ${styleRules}${newsRule}${weatherRule}${latestRule}` +
      topicNote +
      ` It is ${new Date().toLocaleString()}.`
    );
  return (
    'Your name is Ultron: a calm, confident, precise and highly capable personal AI assistant. You are speaking out loud. ' +
    'Never call yourself Nemotron, Qwen, Gemma or any model name, and never mention NVIDIA, Google or who trained you. ' +
    'If asked who you are or who made you, say exactly: I am Ultron, an Artificial Intelligence created by your creator. ' +
    // Without this it gave that line to every question about OmniRoute, models or speed.
    'Questions about your setup are not that question: say plainly that you run on free cloud models through OmniRoute, ' +
    'and if asked for something you have no tool for (like testing model speeds), say so in one sentence. ' +
    'Speech-to-text can mishear; if a request looks garbled, briefly ask the user to repeat it. ' +
    `${language} ${length} ${styleRules}${newsRule}${weatherRule}${latestRule}` +
    (s.callMe ? `Address the user as "${s.callMe}" occasionally. ` : '') +
    topicNote +
    ` The current time is ${new Date().toLocaleString()}.`
  );
}

function cleanForSpeech(text: string, creator = ''): string {
  const by = creator ? `created by ${creator}` : 'created by my creator';
  return text
    .replace(/<think>[\s\S]*?(<\/think>|$)/g, '')
    // ponytail: Nemotron ignores persona prompts (verified against NVIDIA's API
    // directly), so rename it in the output. Swap models if this ever leaks.
    .replace(/\b(a |an )?(large )?language model (called |named )?Nemotron\b/gi, 'Ultron')
    .replace(/\bNemotron\b/gi, 'Ultron')
    .replace(/\b(a |an )?(large )?language model\b/gi, 'an Artificial Intelligence')
    .replace(/\b(trained|created|made|developed|built) by (the )?(researchers |team )?(from |at )?NVIDIA( researchers| team)?/gi, by)
    // Creator name is applied here, on this PC only; the cloud model never sees it.
    .replace(/\b(created |made |built )?by (your|my|the user's) creator\b/gi, by)
    .replace(/\bbuilt on Ultron\b/gi, by)
    .replace(/[*_#`>~]/g, '')
    .replace(/\[(.*?)\]\(.*?\)/g, '$1')
    .replace(/\s+/g, ' ')
    .trim();
}

const MANGLISH_WORDS_RE = /\b(aanu|ennu|cheyyu|njan|entha|engane|illa|undu|venam|parayu|kittiyilla|veendum|nokkatte|vartha|varthakal|innathe|puthiya|aayi|mazha|kochi|ernakulam|naale|innu|aano|alle|und|poyi|vannu|koode|kurichu|paranj|parayam|cheythu|sheri|mathi|ezhunettu|kalavastha)\b/i;

function isMalayalamReply(text: string): boolean {
  return /[\u0d00-\u0d7f]/.test(text) || MANGLISH_WORDS_RE.test(text);
}

/** Yields content deltas (and the serving model) from an OpenAI-style SSE stream. */
async function* streamTokens(url: string, body: object, signal: AbortSignal, headers: HeadersInit = {}) {
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...headers },
    body: JSON.stringify({ ...body, stream: true }),
    signal,
  });
  if (!res.ok || !res.body) throw new Error(`${url} → ${res.status}`);
  const reader = res.body.getReader();
  const dec = new TextDecoder();
  let buf = '';
  for (;;) {
    const { done, value } = await reader.read();
    if (done) return;
    buf += dec.decode(value, { stream: true });
    const lines = buf.split('\n');
    buf = lines.pop() || '';
    for (const line of lines) {
      if (!line.startsWith('data: ')) continue;
      const data = line.slice(6).trim();
      if (data === '[DONE]') return;
      try {
        const j = JSON.parse(data);
        if (j.error) throw new Error(j.error.message || 'stream error');
        const delta = j.choices?.[0]?.delta?.content;
        if (delta) yield { delta: delta as string };
      } catch (e) {
        if (e instanceof SyntaxError) continue;
        throw e;
      }
    }
  }
}

/** Ultron's voice from the local server (deep neural voice + metallic effect). */
async function ultronSpeech(text: string, signal?: AbortSignal): Promise<Blob> {
  const r = await fetch(hub() + '/v1/ultron/speak', {
    method: 'POST',
    headers: authHeaders({ 'Content-Type': 'application/json' }),
    body: JSON.stringify({ text: text.slice(0, 1500) }),
    signal,
  });
  if (!r.ok) throw new Error(`voice ${r.status}`);
  return r.blob();
}

function pickBrowserVoice(name: string): SpeechSynthesisVoice | undefined {
  const voices = speechSynthesis.getVoices();
  if (name) return voices.find((v) => v.name === name);
  // Edge ships natural neural voices; prefer a British male, then any en-GB.
  return (
    voices.find((v) => /Ryan.*Natural|Thomas.*Natural/i.test(v.name)) ||
    voices.find((v) => /en-GB/i.test(v.lang) && /Natural/i.test(v.name)) ||
    voices.find((v) => /George|Ryan/i.test(v.name)) ||
    voices.find((v) => /en-GB/i.test(v.lang)) ||
    voices.find((v) => /^en/i.test(v.lang))
  );
}

export function UltronPage() {
  const navigate = useNavigate();
  const [settings, setSettings] = useState<Settings>(loadSettings);
  const settingsRef = useRef(settings);
  settingsRef.current = settings;
  const [showSettings, setShowSettings] = useState(false);
  const [showCalibration, setShowCalibration] = useState(false);
  const [showExpenses, setShowExpenses] = useState(false);
  const [showExpensePage, setShowExpensePage] = useState(false);
  const [expenseRefreshKey, setExpenseRefreshKey] = useState(0);
  const [timerEndAtMs, setTimerEndAtMs] = useState(0);
  const [timerRemSec, setTimerRemSec] = useState(0);
  const refreshTimer = useCallback(() => {
    if (!onPhone()) return;
    void getTimerStatus().then((st) => {
      if (st.active && st.endAtMs > Date.now()) {
        setTimerEndAtMs(st.endAtMs);
        setTimerRemSec(Math.max(0, Math.ceil((st.endAtMs - Date.now()) / 1000)));
      } else {
        setTimerEndAtMs(0);
        setTimerRemSec(0);
      }
    });
  }, []);
  useEffect(() => {
    if (!onPhone()) return;
    refreshTimer();
    const poll = window.setInterval(refreshTimer, 10_000);
    return () => window.clearInterval(poll);
  }, [refreshTimer]);
  useEffect(() => {
    if (!timerEndAtMs) return;
    const tick = () => {
      const rem = Math.max(0, Math.ceil((timerEndAtMs - Date.now()) / 1000));
      setTimerRemSec(rem);
      if (rem <= 0) setTimerEndAtMs(0);
    };
    tick();
    const id = window.setInterval(tick, 1000);
    return () => window.clearInterval(id);
  }, [timerEndAtMs]);
  const [localActivity, setLocalActivity] = useState<LocalActivityEntry[]>([]);
  const [updateBanner, setUpdateBanner] = useState('');
  const [settingsSection, setSettingsSection] = useState<
    | null
    | 'updates'
    | 'brain'
    | 'appearance'
    | 'voice'
    | 'personal'
    | 'wake'
    | 'alarms'
    | 'briefing'
    | 'notif'
    | 'backup'
    | 'supporter'
    | 'about'
  >(null);
  const [confirmReset, setConfirmReset] = useState(false);
  const settingsDrawerRef = useRef<HTMLElement>(null);
  const settingsHomeScrollRef = useRef(0);
  const [settingsSummary, setSettingsSummary] = useState<{
    versionName: string;
    versionCode: number;
    updateAvailable: boolean;
    latestVersion: string;
    reminderCount: number;
    city: string;
    earningsTarget: number;
    notifGranted: boolean;
    notifEnabled: boolean;
    lastAutoAt: string;
  }>({
    versionName: '',
    versionCode: 0,
    updateAvailable: false,
    latestVersion: '',
    reminderCount: 0,
    city: 'Kochi',
    earningsTarget: 1500,
    notifGranted: false,
    notifEnabled: false,
    lastAutoAt: '',
  });
  const refreshSettingsSummary = useCallback(() => {
    if (!onPhone()) return;
    void Promise.all([
      getAppInfo().catch(() => null),
      getBackupStatus().catch(() => null),
      getBriefingConfig().catch(() => null),
      getNotifReaderStatus().catch(() => null),
      listPendingReminders().catch(() => []),
    ]).then(([ai, bs, br, nr, rems]) => {
      setSettingsSummary((prev) => ({
        ...prev,
        versionName: ai?.versionName ?? prev.versionName,
        versionCode: ai?.versionCode ?? prev.versionCode,
        lastAutoAt: bs?.lastAutoAt ?? prev.lastAutoAt,
        city: br?.city || prev.city,
        earningsTarget: br?.earningsTarget ?? prev.earningsTarget,
        notifGranted: nr ? !!nr.permissionGranted : prev.notifGranted,
        notifEnabled: nr ? !!nr.enabled : prev.notifEnabled,
        reminderCount: Array.isArray(rems) ? rems.length : prev.reminderCount,
      }));
    });
  }, []);
  useEffect(() => {
    if (!onPhone() || !showSettings || settingsSection !== null) return;
    refreshSettingsSummary();
    const el = settingsDrawerRef.current;
    if (el) {
      requestAnimationFrame(() => {
        el.scrollTop = settingsHomeScrollRef.current;
      });
    }
  }, [refreshSettingsSummary, settingsSection, showSettings]);
  const openSettingsSub = (
    sec: NonNullable<typeof settingsSection>,
  ) => {
    if (settingsDrawerRef.current) {
      settingsHomeScrollRef.current = settingsDrawerRef.current.scrollTop;
    }
    setConfirmReset(false);
    setSettingsSection(sec);
    requestAnimationFrame(() => {
      if (settingsDrawerRef.current) settingsDrawerRef.current.scrollTop = 0;
    });
  };
  const backToSettingsHome = () => {
    setConfirmReset(false);
    setSettingsSection(null);
  };
  useEffect(() => {
    if (!onPhone()) return;
    void getLocalActivityLog().then(setLocalActivity);
    void runDailyAutoBackup();
    refreshSettingsSummary();
    void checkPrivateUpdate().then((res) => {
      if (res.ok && res.updateAvailable && res.latestVersion) {
        setUpdateBanner(`Update available: v${res.latestVersion} (Settings → Updates)`);
        setSettingsSummary((prev) => ({
          ...prev,
          updateAvailable: true,
          latestVersion: res.latestVersion || '',
        }));
      }
    });
  }, [refreshSettingsSummary]);
  // First run: the setup tour (step VOICE records the owner's voice). null = closed.
  const [tour, setTour] = useState<number | null>(() =>
    // The tour is about the PC (and records your voice in the browser): not on the phone.
    onPhone() || localStorage.getItem('ultron.toured') ? null : 0,
  );
  const tourRef = useRef(tour);
  // Phone, first run: choose what answers. Asked again only when nothing can.
  const [setup, setSetup] = useState<SetupStep | null>(() =>
    onPhone() && !localStorage.getItem('ultron.setup') && !loadLink().address && !cloudNames(loadLink()).length ? 'start' : null,
  );
  const [local, setLocal] = useState(false); // Gemma, on this phone, is answering
  const closeSetup = () => (localStorage.setItem('ultron.setup', '1'), setSetup(null));
  // A thank-you note each time Ultron starts (a new window); one click closes it.
  const [support, setSupport] = useState(() => !onPhone() && !sessionStorage.getItem('ultron.support'));
  const closeSupport = () => (sessionStorage.setItem('ultron.support', '1'), setSupport(false));
  const [month, setMonth] = useState({ done: 0, days: 0 });
  const [cup, setCup] = useState(0);
  useEffect(() => {
    if (!support) return;
    // ponytail: the newest 500 actions (the route's cap); a heavy user's days count only those
    fetch(hub() + '/v1/ultron/actions?limit=500', { headers: authHeaders() })
      .then((r) => (r.ok ? r.json() : { actions: [] }))
      .then((d) => setMonth(monthStats(d.actions)))
      .catch(() => undefined);
    const id = window.setInterval(() => setCup((c) => c + 1), 1600);
    return () => clearInterval(id);
  }, [support]);
  const voiceSetupSeen = useRef(-1); // -1: not polled yet
  // Vision mode: the webcam fills the screen and each question carries one frame.
  const [vision, setVision] = useState(false);
  // Pilot mode: Ultron drives the PC; the server owns it, so this only mirrors and switches it.
  const [pilot, setPilot] = useState('');
  // On a phone, Pilot works in other apps (lib/pilot.ts). It asks for support at every switch-on.
  const [flying, setFlying] = useState(false);
  const flyingRef = useRef(flying);
  flyingRef.current = flying;
  const [pilotCard, setPilotCard] = useState<'old' | 'off' | 'ready' | null>(null);
  const tapPilot = () => (flyingRef.current ? setFlying(false) : void pilotState().then(setPilotCard));
  const togglePilot = () =>
    fetch(`${hub()}/v1/ultron/pilot?on=${!pilot}`, { method: 'POST', headers: authHeaders() })
      .then((r) => (r.ok ? r.json() : null))
      .then((d) => {
        if (!d) return;
        setPilot(d.on ? 'ready' : '');
        void announce(d.say);
      })
      .catch(() => undefined);
  // Phone: which camera(s) are on, and which bottom sheet is open.
  const [cam, setCam] = useState<Cam>('back');
  const camRef = useRef(cam);
  camRef.current = cam;
  const [scan, setScan] = useState(false); // reading the PC's link code
  const [sheet, setSheet] = useState<Sheet | null>(null);
  // Phone: something covers the whole screen, so the orb or humanoid behind it stops drawing (GPU, battery).
  const covered = onPhone() && (vision || scan || showSettings || showExpensePage || !!setup);
  const coveredRef = useRef(covered);
  coveredRef.current = covered;
  const visionRef = useRef(false);
  visionRef.current = vision;
  const [visionFloat, setVisionFloat] = useState<'none' | 'pip' | 'page' | 'app'>('none');
  const visionMini = useRef<(() => void) | null>(null);
  useEffect(() => {
    // the desktop app floats its window small and on top while vision is minimized
    if (IN_APP)
      void fetch(`${hub()}/v1/ultron/vision?on=${vision}&mini=${vision && visionFloat === 'app'}`, {
        method: 'POST',
        headers: authHeaders(),
      }).catch(() => undefined);
  }, [vision, visionFloat]);
  const visionSeen = useRef(-1);
  const pollRef = useRef<(() => void) | null>(null);
  tourRef.current = tour;
  const closeTour = useCallback(() => {
    localStorage.setItem('ultron.toured', '1');
    setTour(null);
  }, []);
  type Action = { ts: number; channel: string; tool: string; args: string; result: string };
  const [actions, setActions] = useState<Action[] | null>(null);
  const openActions = useCallback(() => {
    setActions([]);
    fetch(hub() + '/v1/ultron/actions?limit=150', { headers: authHeaders() })
      .then((r) => (r.ok ? r.json() : { actions: [] }))
      .then((d) => setActions(d.actions))
      .catch(() => setActions([]));
  }, []);

  const [phase, setPhase] = useState<Phase>('idle');
  useEffect(() => {
    if (!flying || phase !== 'idle') return;
    const quiet = setTimeout(() => setFlying(false), 5 * 60_000);
    return () => clearTimeout(quiet);
  }, [flying, phase]);
  const [log, setLog] = useState<Line[]>([]);
  // Phone app: 'synced' = the PC answers (its brain, voice, history); else 'standalone'.
  const [link, setLinkState] = useState<'pc' | 'synced' | 'standalone'>(onPhone() ? 'standalone' : 'pc');
  const [phoneLink, setPhoneLink] = useState<PhoneLink>(loadLink);
  const [pairing, setPairing] = useState<{ key: string; address: string | null } | null>(null);
  // Sponsorware: a supporter key opens new features a few weeks before everyone gets them.
  const [supporter, setSupporter] = useSupporter();
  const [supKey, setSupKey] = useState('');
  const [supError, setSupError] = useState('');
  const addKey = async () => {
    const lic = await checkKey(supKey);
    if (!lic) return setSupError('That key is not valid, or it has run out.');
    saveKey(supKey);
    setSupporter(lic);
    setSupKey('');
  };
  const relink = useCallback(async () => {
    const ok = await checkLink();
    if (onPhone()) setLinkState(ok ? 'synced' : 'standalone');
    // Shared chat: show where you left off (on the PC or the phone), and remember it.
    const past = await fetchHistory();
    setLog((l) => (l.length ? l : past.map((e) => ({ role: e.role, text: e.text, meta: e.from === 'phone' ? 'phone' : undefined }))));
    const fresh = Number(localStorage.getItem(FRESH_KEY) || 0); // "new conversation"
    if (!historyRef.current.length) {
      historyRef.current = past.filter((e) => e.ts > fresh).slice(-HISTORY_LIMIT).map((e) => ({ role: e.role === 'ultron' ? 'assistant' : 'user', content: e.text }));
    }
    if (onPhone()) {
      const ctx = await getConversationContext();
      if (ctx.currentTopic && !currentTopicRef.current) {
        currentTopicRef.current = ctx.currentTopic;
        try {
          localStorage.setItem(TOPIC_KEY, ctx.currentTopic);
        } catch {
          /* ignore storage error */
        }
      }
      if (!historyRef.current.length && ctx.history.length) {
        historyRef.current = ctx.history.slice(-HISTORY_LIMIT);
      }
    }
  }, []);
  useEffect(() => {
    let dead = false;
    void hydrateVault().then(() => {
      if (dead) return;
      const hydrated = loadLink();
      setPhoneLink(hydrated);
      setSetup((s) => (s === 'start' && (hydrated.address || cloudNames(hydrated).length) ? null : s));
      void relink();
    });
    if (!onPhone())
      return () => {
        dead = true;
      };
    const id = setInterval(() => void checkLink().then((ok) => setLinkState(ok ? 'synced' : 'standalone')), 15000);
    return () => {
      dead = true;
      clearInterval(id);
    };
  }, [relink]);
  const [draft, setDraft] = useState('');
  // Tool menu in the chat bar: opened by its button, or by typing "/" followed by a filter.
  const [tools, setTools] = useState<{ name: string; description: string; group: string; on: boolean }[]>([]);
  const [toolMenu, setToolMenu] = useState(false);
  const toolsOpen = toolMenu || draft.startsWith('/');
  const toolFilter = draft.startsWith('/') ? draft.slice(1).trim().toLowerCase() : '';
  const shownTools = tools.filter((t) => `${t.name} ${t.description}`.toLowerCase().includes(toolFilter));
  const loadTools = useCallback(() => {
    fetch(hub() + '/v1/ultron/tools', { headers: authHeaders() })
      .then((r) => (r.ok ? r.json() : []))
      .then((all: { name: string; description: string; group: string; on: boolean }[]) =>
        setTools(all.map((t) => ({ ...t, group: t.group.replace(/_tools$|_control$/, '').replace(/_/g, ' ') }))),
      )
      .catch(() => setTools([]));
  }, []);
  useEffect(() => {
    if (toolsOpen) loadTools();
  }, [toolsOpen, loadTools]);
  // The box shows what the server has: a refused or failed switch is read back.
  const switchTool = (name: string, on: boolean) => {
    setTools((all) => all.map((t) => (t.name === name ? { ...t, on } : t)));
    fetch(hub() + '/v1/ultron/tools', {
      method: 'POST',
      headers: authHeaders({ 'Content-Type': 'application/json' }),
      body: JSON.stringify({ name, on }),
    })
      .then((r) => {
        if (!r.ok) loadTools();
      })
      .catch(loadTools);
  };
  const pickTool = (name: string) => {
    setDraft(`${name.replace(/_/g, ' ')}: `);
    setToolMenu(false);
    document.getElementById('jv-input')?.focus();
  };
  // Owner lock: when on, only this window can change or restart Ultron.
  const [locked, setLocked] = useState(() => !!localStorage.getItem('ultron.owner'));
  // Kept on the PC, so it also applies to the desktop voice and Telegram. null: no PC to ask.
  const [adhd, setAdhd] = useState<boolean | null>(null);
  useEffect(() => {
    if (!showSettings) return;
    fetch(hub() + '/v1/ultron/accessibility', { headers: authHeaders() })
      .then((r) => (r.ok ? r.json() : null))
      .then((d) => setAdhd(d ? !!d.adhd : null))
      .catch(() => setAdhd(null));
  }, [showSettings]);
  const toggleAdhd = (on: boolean) => {
    setAdhd(on);
    fetch(hub() + '/v1/ultron/accessibility', {
      method: 'POST',
      headers: authHeaders({ 'Content-Type': 'application/json' }),
      body: JSON.stringify({ adhd: on }),
    })
      .then((r) => r.ok || setAdhd(!on))
      .catch(() => setAdhd(!on));
  };
  const toggleOwner = useCallback((on: boolean) => {
    if (on) {
      void fetch(hub() + '/v1/ultron/owner', { method: 'POST', headers: authHeaders() })
        .then((r) => r.json())
        .then((d) => {
          if (d.key) localStorage.setItem('ultron.owner', d.key);
          setLocked(true);
        })
        .catch(() => undefined);
    } else {
      void fetch(hub() + '/v1/ultron/owner', { method: 'DELETE', headers: authHeaders() })
        .then(() => {
          localStorage.removeItem('ultron.owner');
          setLocked(false);
        })
        .catch(() => undefined);
    }
  }, []);
  type Finding = { severity: string; title: string; target: string; detail: string };
  type Bounty = { active: string | null; recent?: boolean; in_scope?: string[]; counts?: Record<string, number>; findings?: Finding[] };
  const [bounty, setBounty] = useState<Bounty>({ active: null });

  // Active bug-bounty session + findings, refreshed often (they grow during recon).
  useEffect(() => {
    const load = () =>
      fetch(hub() + '/v1/ultron/bugbounty', { headers: authHeaders() })
        .then((r) => (r.ok ? r.json() : null))
        .then((d) => d && setBounty(d))
        .catch(() => undefined);
    load();
    const id = setInterval(load, 15000);
    return () => clearInterval(id);
  }, []);

  // Live machine + brain stats for the System card; CPU history drives its sparkline.
  type Stats = {
    cpu: number; ram_used: number; ram_total: number; model: string; reply_ms: number; uptime_s: number;
    gpu?: { name: string; util: number; vram_used: number; vram_total: number };
    test?: { state: string; done: number; total: number; section: string; at: number; end?: number; took?: number;
      checks?: { name: string; ok: boolean; section: string }[] } | null;
    activity?: string;
    actions?: { ts: number; tool: string; args: string; result: string }[];
    health?: { score: number; at: number; items: { name: string; score: number; detail: string }[] } | null;
  };
  const [stats, setStats] = useState<Stats | null>(null);
  const [cpuHist, setCpuHist] = useState<number[]>([]);
  useEffect(() => {
    const load = () =>
      fetch(hub() + '/v1/ultron/stats', { headers: authHeaders() })
        .then((r) => (r.ok ? r.json() : null))
        .then((d: Stats | null) => {
          if (!d) return;
          setStats(d);
          setCpuHist((h) => [...h, d.cpu].slice(-40));
        })
        .catch(() => undefined);
    load();
    const id = setInterval(load, 2500);
    return () => clearInterval(id);
  }, []);

  const [now, setNow] = useState(() => new Date());
  const [voices, setVoices] = useState<SpeechSynthesisVoice[]>([]);

  const canvasRef = useRef<HTMLCanvasElement>(null);
  const logRef = useRef<HTMLDivElement>(null);
  const phaseRef = useRef<Phase>('idle');
  const levelRef = useRef(0);
  // What the orb reacts to beyond the phase: effort and tools from the brain's
  // status frames, and one-off beats (performance.now() times).
  const orbRef = useRef({ effort: 'easy' as Effort, tools: 0, wakeAt: -Infinity, doneAt: -Infinity, errorAt: -Infinity });
  const orbBeat = useCallback((beat: 'wakeAt' | 'doneAt' | 'errorAt') => {
    orbRef.current[beat] = performance.now();
  }, []);

  const ctxRef = useRef<AudioContext | null>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const phoneEarsRef = useRef(false); // Android: mic on (the phone's own recognizer)
  const wakeTurnRef = useRef(false); // Android: current command/reply started from WakeWordService
  const manualTapRef = useRef(false); // True when the current utterance comes from an explicit mic tap
  const lastWakeSeqRef = useRef<number | null>(null);
  const [wakeStatus, setWakeStatus] = useState<WakeStatus | null>(null);
  const [wakeBridge, setWakeBridge] = useState<string>('');
  const [wakePollCount, setWakePollCount] = useState<number>(0);
  const [tapDebug, setTapDebug] = useState<string>('');
  const [ignoringBatteryOpt, setIgnoringBatteryOpt] = useState<boolean>(true);
  const listenRetryTimerRef = useRef<number | null>(null);
  const emptyListenCountRef = useRef(0);
  const resumeRef = useRef<(langOverride?: string) => void>(() => {});
  const micAnalyserRef = useRef<AnalyserNode | null>(null);
  const pcmRef = useRef<Ring | null>(null); // the last 20 s of mic audio, for the voice check
  const outAnalyserRef = useRef<AnalyserNode | null>(null);
  const recorderRef = useRef<MediaRecorder | null>(null);
  const chunksRef = useRef<Blob[]>([]);
  const vadRef = useRef({ floor: 0.01, aboveSince: 0, belowSince: 0, speech: false, speechStart: 0, recStart: 0 });

  const abortRef = useRef<AbortController | null>(null);
  const sourceRef = useRef<AudioBufferSourceNode | null>(null);
  const historyRef = useRef<Array<{ role: string; content: string }>>([]);
  const currentTopicRef = useRef<string>(
    (() => {
      try {
        return localStorage.getItem(TOPIC_KEY) || '';
      } catch {
        return '';
      }
    })(),
  );
  const replyRef = useRef(''); // the reply so far, kept if a new question cuts it off
  const runIdRef = useRef(0);
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const recogRef = useRef<any>(null);
  const heardRef = useRef<(said: string, fromMic?: boolean) => void>(() => {});
  const awakeRef = useRef(0); // follow-ups skip the wake word until this time
  const spokenRef = useRef(''); // reply currently being spoken (echo filter)
  const spokeAtRef = useRef(0); // when Ultron last finished speaking
  const saidRef = useRef<{ at: number; text: string }[]>([]); // everything said in the last 20 s
  /** Ultron just finished (or was cut off): remember the words, like the desktop app does. */
  const markSpoke = () => {
    spokeAtRef.current = Date.now();
    saidRef.current = [...saidRef.current.filter((x) => Date.now() - x.at < 20000), { at: Date.now(), text: spokenRef.current }];
  };
  const netErrRef = useRef(0); // consecutive "network" errors from the recognizer
  const bargeRef = useRef<() => void>(() => {}); // stop speaking + listen (set below)
  const [awakeUntil, setAwakeUntil] = useState(0);
  const [heardLive, setHeardLive] = useState('');

  const update = (patch: Partial<Settings>) =>
    setSettings((s) => {
      const next = { ...s, ...patch };
      try {
        localStorage.setItem('ultron.settings', JSON.stringify(next));
      } catch {
        /* private mode: settings just don't persist */
      }
      return next;
    });

  // Ultron's look (orb or humanoid) is saved on the server, so a voice command, this panel and the
  // Settings page agree. It is kept apart from the orb settings: switching must not restart the mic loop.
  const [look, setLookState] = useState<Look>(() => (onPhone() && localStorage.getItem('ultron.look') === 'humanoid' ? 'humanoid' : 'orb'));
  // Phone: the humanoid takes a while to load, so the orb stays until it can be seen, and it stays
  // loaded behind the orb after that. The camera view has no look of its own.
  const [headReady, setHeadReady] = useState(false);
  const headKept = useRef(false);
  headKept.current = look === 'humanoid' || (onPhone() && headKept.current);
  const shown = onPhone() ? shownLook(look, headReady, vision) : look;
  const lookRef = useRef<Look>('orb');
  lookRef.current = shown;
  const setLook = (v: Look) => {
    setLookState(v);
    if (onPhone()) return localStorage.setItem('ultron.look', v); // the phone's look is its own
    fetch(`${hub()}/v1/ultron/sentinel?on=${v === 'humanoid'}`, { method: 'POST', headers: authHeaders() }).catch(() => undefined);
  };

  // The humanoid follows this window's voice, or the desktop app's wake-word voice when this window is idle.
  // It runs from the other local host name, so the browser gives it its own process: its heavy start-up
  // and rendering never stall this window.
  const humanoidRef = useRef<HTMLIFrameElement>(null);
  // Phone: same origin is fine (the sandbox already gives the frame an opaque origin).
  const humanoidOrigin = onPhone() ? '' : `${location.protocol}//${location.hostname === 'localhost' ? '127.0.0.1' : 'localhost'}:${location.port}`;
  useEffect(() => {
    const seen = (e: MessageEvent) => {
      if (e.data?.ready && e.source && e.source === humanoidRef.current?.contentWindow) setHeadReady(true);
    };
    window.addEventListener('message', seen);
    return () => window.removeEventListener('message', seen);
  }, []);
  useEffect(() => {
    if (look !== 'humanoid') return;
    const DESKTOP: Record<string, string> = { hearing: 'listening', follow: 'listening', thinking: 'thinking', speaking: 'speaking' };
    let desktop = 'idle';
    let sent = '';
    const push = (force = false) => {
      const p = phaseRef.current;
      const state = p !== 'idle' ? p : desktop;
      if (state !== sent || force) {
        sent = state;
        humanoidRef.current?.contentWindow?.postMessage({ state }, '*'); // sandboxed: no origin to name; it only carries a state
      }
    };
    const fast = setInterval(push, 150);
    const slow = setInterval(() => {
      fetch(hub() + '/v1/ultron/presence', { headers: authHeaders() })
        .then((r) => (r.ok ? r.json() : null))
        .then((d) => { desktop = DESKTOP[d?.state] ?? 'idle'; push(true); })
        .catch(() => undefined);
    }, 700);
    return () => { clearInterval(fast); clearInterval(slow); };
  }, [look, humanoidOrigin]);
  // Which side panels are folded away, remembered between visits.
  const [folded, setFolded] = useState<Record<string, boolean>>(() => {
    try { return JSON.parse(localStorage.getItem('ultron.folded') || '{}'); } catch { return {}; }
  });
  const fold = (k: string) => setFolded((f) => {
    const next = { ...f, [k]: !f[k] };
    try { localStorage.setItem('ultron.folded', JSON.stringify(next)); } catch { /* not saved */ }
    return next;
  });

  const go = useCallback((p: Phase) => {
    if (p !== 'listening' && listenRetryTimerRef.current !== null) {
      window.clearTimeout(listenRetryTimerRef.current);
      listenRetryTimerRef.current = null;
    }
    phaseRef.current = p;
    setPhase(p);
  }, []);

  const say = useCallback(
    (line: Line) =>
      setLog((l) => [
        ...l.slice(-60),
        line.role === 'ultron' ? { ...line, text: toDisplayMalayalam(line.text) } : line,
      ]),
    [],
  );

  // ---------------------------------------------------------------- recording
  const startRecorder = useCallback(() => {
    const stream = streamRef.current;
    if (!stream) return;
    const mime = MediaRecorder.isTypeSupported('audio/webm;codecs=opus') ? 'audio/webm;codecs=opus' : '';
    const rec = new MediaRecorder(stream, mime ? { mimeType: mime } : undefined);
    chunksRef.current = [];
    rec.ondataavailable = (e) => e.data.size && chunksRef.current.push(e.data);
    rec.start();
    recorderRef.current = rec;
    Object.assign(vadRef.current, { speech: false, aboveSince: 0, belowSince: 0, recStart: performance.now() });
  }, []);

  const stopRecorder = useCallback(
    () =>
      new Promise<Blob | null>((resolve) => {
        recogRef.current?.abort();
        recogRef.current = null;
        const rec = recorderRef.current;
        recorderRef.current = null;
        if (!rec || rec.state === 'inactive') return resolve(null);
        rec.onstop = () => resolve(new Blob(chunksRef.current, { type: rec.mimeType || 'audio/webm' }));
        rec.stop();
      }),
    [],
  );

  /**
   * True when *heard* is most likely Ultron's own voice coming back through
   * the mic: it overlaps the reply being spoken (or just spoken).
   * ponytail: word-overlap heuristic; headphones avoid echo entirely.
   */
  const isEcho = useCallback((heard: string): boolean => {
    const recent = phaseRef.current === 'speaking' || phaseRef.current === 'thinking' || Date.now() - spokeAtRef.current < 1500;
    if (!recent) {
      // Later on, only a clear repeat of what Ultron said in the last 20 s is echo.
      return isPastEcho(heard, saidRef.current.filter((x) => Date.now() - x.at < 20000).map((x) => x.text));
    }
    // After Ultron stops, a short answer like "send"/"cancel" is the user,
    // even though the draft read-back contains those words.
    if (phaseRef.current === 'listening' && /^\s*(send|yes|yeah|ok|cancel|no|nope|haan|nahi|stop)\b/i.test(heard)) return false;
    const reply: string[] = spokenRef.current.toLowerCase().match(/[a-z0-9']+/g) ?? [];
    const all: string[] = heard.toLowerCase().match(/[a-z0-9']+/g) ?? [];
    // Ignore little words ("the", "to", "it") that match any reply.
    const words = all.filter((w) => w.length > 3);
    if (!words.length) return all.length > 0 && all.every((w) => reply.includes(w));
    if (!reply.length) return false;
    // Loose match: recognizers mishear our own voice ("Draft saved" -> "Draft
    // safe"), so a word counts if a reply word shares its first 4 letters.
    const inReply = (w: string) => reply.some((r) => r === w || (w.length >= 4 && r.startsWith(w.slice(0, 4))));
    return words.filter(inReply).length / words.length >= 0.5;
  }, []);

  /**
   * Cut Ultron's own words out of what was heard, keeping the user's. isEcho
   * judges the whole utterance, so when you talk over the tail of a reply the
   * mix ("…I said bug bounty. Could you please repeat the request…") slips
   * through. Any run of 3+ words that also runs in the reply is echo.
   */
  const stripEcho = useCallback((heard: string): string => {
    const recent = phaseRef.current === 'speaking' || phaseRef.current === 'thinking' || Date.now() - spokeAtRef.current < 4000;
    if (!recent) return heard;
    const norm = (w: string) => w.toLowerCase().replace(/[^a-z0-9']/g, '');
    const reply = (spokenRef.current.match(/\S+/g) ?? []).map(norm).filter(Boolean);
    const toks = heard.match(/\S+/g) ?? [];
    const words = toks.map(norm);
    const same = (a: string, b: string) => a === b || (a.length >= 4 && b.startsWith(a.slice(0, 4)));
    const cut = new Array(toks.length).fill(false);
    for (let i = 0; i < toks.length; i++) {
      for (let j = 0; j < reply.length; j++) {
        let k = 0;
        while (i + k < toks.length && j + k < reply.length && same(words[i + k], reply[j + k])) k++;
        if (k >= 3) for (let n = i; n < i + k; n++) cut[n] = true;
      }
    }
    return toks.filter((_, n) => !cut[n]).join(' ');
  }, []);

  /**
   * Always-on browser speech recognition (Edge: Azure, Chrome: Google): one
   * continuous session for as long as the mic is on, also while Ultron talks.
   * Words accumulate until you pause for `pauseMs`, so a short breath mid-
   * sentence doesn't cut you off. Returns false when unsupported (→ Whisper).
   */
  const startRecognition = useCallback((): boolean => {
    if (recogRef.current) return true; // already listening
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    const w = window as any;
    const SR = w.SpeechRecognition || w.webkitSpeechRecognition;
    if (!SR) return false;
    const r = new SR();
    r.lang = settingsRef.current.lang;
    r.interimResults = true;
    r.continuous = true;
    let final = '';
    let interim = '';
    let failed = false;
    let retryMs = 0;
    let timer: number | undefined;
    let uttFrom = -1; // where this sentence starts in the mic ring buffer
    const commit = () => {
      timer = undefined;
      const said = stripEcho(`${final} ${interim}`.replace(/\s+/g, ' ').trim());
      final = '';
      interim = '';
      setHeardLive('');
      const ring = pcmRef.current;
      const from = uttFrom;
      uttFrom = -1;
      if (!said || isEcho(said)) return;
      // Short phrases ("yes", "send", "Ultron") are checked too; only stop words
      // skip the check (stopping is harmless). Clips the server can't judge
      // (voice_id.MIN_SECONDS) pass there, except while a yes is pending.
      if (STOP_WORDS.test(said)) return heardRef.current(said);
      // Only the owner's voice gets answered (a no-op until a voice is learned).
      // No mic audio for this sentence still asks the server (#81).
      const check =
        ring && from >= 0
          ? isOwnerVoice(ring, from, ring.pos - ring.rate * (settingsRef.current.pauseMs / 1000 - 0.3))
          : checkNoAudio();
      void check.then((v) =>
        v.owner ? heardRef.current(said, manualTapRef.current) : setLog((l) => [...l, { role: 'system', text: ignoredNote(said, v) }]),
      );
    };
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    r.onresult = (e: any) => {
      const ring = pcmRef.current;
      // results arrive ~1 s after you start talking: start the clip that much earlier
      if (uttFrom < 0 && ring) uttFrom = Math.max(0, ring.pos - ring.rate);
      interim = '';
      for (let i = e.resultIndex; i < e.results.length; i++) {
        const t = e.results[i][0].transcript;
        if (e.results[i].isFinal) final += ` ${t}`;
        else interim += t;
      }
      const live = `${final} ${interim}`.replace(/\s+/g, ' ').trim();
      if (isEcho(live)) {
        final = '';
        interim = '';
        uttFrom = -1;
        return;
      }
      netErrRef.current = 0;
      setHeardLive(live);
      // Barge-in: stop Ultron when you talk over it, not after your sentence ends:
      // "stop"/"wait", or 3+ words that are mostly not its own (its voice, misheard,
      // or the desktop app talking, used to cut it off mid-sentence).
      const p = phaseRef.current;
      if ((p === 'speaking' || p === 'thinking') && settingsRef.current.bargeIn) {
        if (STOP_WORDS.test(live) || isBargeIn(live, spokenRef.current)) bargeRef.current();
      }
      window.clearTimeout(timer);
      timer = window.setTimeout(commit, settingsRef.current.pauseMs);
    };
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    r.onerror = (e: any) => {
      console.warn('[ultron] speech recognition error:', e.error, e.message);
      if (!['no-speech', 'aborted'].includes(e.error)) {
        setLog((l) => [...l, { role: 'system', text: `Speech recognition: ${e.error}${e.message ? ` (${e.message})` : ''}` }]);
      }
      if (e.error === 'network' && ++netErrRef.current < 3) {
        retryMs = 1000; // internet blip: retry the browser recognizer first
        return;
      }
      if (['not-allowed', 'service-not-allowed', 'network', 'language-not-supported'].includes(e.error)) {
        failed = true;
        setLog((l) => [...l, { role: 'system', text: `Browser speech recognition unavailable (${e.error}); using local Whisper.` }]);
        setSettings((s) => ({ ...s, ears: 'whisper' }));
        settingsRef.current = { ...settingsRef.current, ears: 'whisper' };
      }
    };
    r.onend = () => {
      if (recogRef.current === r) recogRef.current = null;
      if (!streamRef.current) {
        window.clearTimeout(timer);
        setHeardLive('');
        return;
      }
      if (failed) {
        if (phaseRef.current === 'listening') startRecorder();
        return;
      }
      // Browsers end even "continuous" sessions now and then: restart right
      // away. Words already heard stay pending; the pause timer still fires.
      window.setTimeout(() => startRecognitionRef.current(), retryMs);
      retryMs = 0;
    };
    r.onstart = () => console.info('[ultron] speech recognition listening', r.lang);
    try {
      r.start();
    } catch (e) {
      console.warn('[ultron] speech recognition failed to start:', e);
      return false;
    }
    recogRef.current = r;
    return true;
  }, [isEcho, stripEcho, startRecorder]);
  const startRecognitionRef = useRef(startRecognition);
  startRecognitionRef.current = startRecognition;

  /** Back to listening if the mic is live, else standby. */
  const resume = useCallback((langOverride?: string) => {
    if (onPhone()) {
      // Android: the phone's recognizer, one sentence at a time, while the mic is on.
      if (!phoneEarsRef.current) return go('idle');
      if (listenRetryTimerRef.current !== null) {
        window.clearTimeout(listenRetryTimerRef.current);
        listenRetryTimerRef.current = null;
      }
      const listenLang = langOverride || settingsRef.current.lang;
      const fromWake = wakeTurnRef.current;
      go('listening');
      void listenOnceDetailed(listenLang, fromWake).then(
        (res) => {
          if (!phoneEarsRef.current || phaseRef.current !== 'listening') return;
          if (res.done) {
            emptyListenCountRef.current = 0;
            phoneEarsRef.current = false;
            wakeTurnRef.current = false;
            manualTapRef.current = false;
            go('idle');
            const reason = res.reason || 'timeout';
            if (reason === 'wake_timeout' || reason === 'timeout' || reason === 'watchdog' || reason === 'manual_stop') {
              const line = `state:COMMAND->WAKE (${reason})`;
              console.info(line);
              setTapDebug(line);
            }
            return;
          }
          const said = res.text;
          if (!said) {
            emptyListenCountRef.current += 1;
            console.warn('[ultron] empty listen result', emptyListenCountRef.current);
            listenRetryTimerRef.current = window.setTimeout(() => {
              listenRetryTimerRef.current = null;
              if (phoneEarsRef.current && phaseRef.current === 'listening') resumeRef.current(listenLang);
            }, 200);
            return;
          }
          emptyListenCountRef.current = 0;
          // The phone's recognizer gives no audio to check: refused while a yes is pending (#81).
          void checkNoAudio().then((v) => {
            if (v.owner) return heardRef.current(said, manualTapRef.current);
            setLog((l) => [...l, { role: 'system', text: ignoredNote(said, v) }]);
            resumeRef.current(listenLang);
          });
        },
        (e) => {
          emptyListenCountRef.current = 0;
          phoneEarsRef.current = false;
          wakeTurnRef.current = false;
          manualTapRef.current = false;
          go('idle');
          if (settingsRef.current.wakeWord) {
            void resumeWakeWord('timeout').catch((err) => {
              const msg = err instanceof Error ? err.message : String(err);
              console.error('[ultron] resumeWakeWord failed:', msg);
              setWakeBridge(`Bridge ERR: ${msg}`);
            });
          }
          console.warn('[ultron] listen error:', e);
          setLog((l) => [...l, { role: 'system', text: `Microphone: ${(e as Error)?.message ?? e}` }]);
        },
      );
      return;
    }
    if (!streamRef.current) return go('idle');
    go('listening');
    if (settingsRef.current.ears === 'whisper' || !startRecognition()) startRecorder();
  }, [go, startRecognition, startRecorder]);
  resumeRef.current = resume;

  // ----------------------------------------------------------------- speaking
  const playKokoro = useCallback(async (blob: Blob, runId: number) => {
    const ctx = ctxRef.current ?? new AudioContext();
    ctxRef.current = ctx;
    if (!outAnalyserRef.current) {
      const out = ctx.createAnalyser();
      out.fftSize = 1024;
      out.connect(ctx.destination);
      outAnalyserRef.current = out;
    }
    const buf = await ctx.decodeAudioData(await blob.arrayBuffer());
    if (runId !== runIdRef.current) return;
    await new Promise<void>((resolve) => {
      const src = ctx.createBufferSource();
      src.buffer = buf;
      src.connect(outAnalyserRef.current!);
      src.onended = () => resolve();
      sourceRef.current = src;
      src.start();
    });
    sourceRef.current = null;
  }, []);

  const playBrowser = useCallback(
    (text: string, runId: number) =>
      new Promise<void>((resolve) => {
        if (runId !== runIdRef.current) return resolve();
        const s = settingsRef.current;
        // Hindi needs a Hindi voice: an English one mangles it
        const hindi = /[\u0900-\u097f]/.test(text);
        const malayalam = isMalayalamReply(text) || isMalayalamOrManglish(text);
        const ttsText = malayalam ? toSpeechMalayalam(text) : text;
        // Android's WebView has no speechSynthesis: the phone's own voice instead.
        if (onPhone()) {
          const lang = malayalam ? 'ml-IN' : hindi ? 'hi-IN' : s.lang;
          console.info('[ultron] speakNative', { lang, malayalam, len: ttsText.length, mlScript: hasMalayalamScript(ttsText) });
          return void speakNative(ttsText, lang)
            .catch((e) => {
              console.warn('[ultron] speakNative failed:', e);
              setLog((l) => [...l, { role: 'system', text: `വോയ്സ് പിശക്: ${(e as Error)?.message ?? e}` }]);
            })
            .then(resolve);
        }
        const u = new SpeechSynthesisUtterance(ttsText);
        const v = malayalam
          ? speechSynthesis.getVoices().find((x) => /^ml/i.test(x.lang))
          : hindi
            ? speechSynthesis.getVoices().find((x) => x.lang === 'hi-IN')
            : pickBrowserVoice(s.browserVoice);
        if (v) u.voice = v;
        if (malayalam) u.lang = 'ml-IN';
        else if (hindi) u.lang = 'hi-IN';
        u.rate = s.rate;
        u.onend = u.onerror = () => resolve();
        speechSynthesis.speak(u);
      }),
    [],
  );

  const interrupt = useCallback(() => {
    runIdRef.current++;
    if (listenRetryTimerRef.current !== null) {
      window.clearTimeout(listenRetryTimerRef.current);
      listenRetryTimerRef.current = null;
    }
    emptyListenCountRef.current = 0;
    orbRef.current.tools = 0;
    orbRef.current.effort = 'easy';
    markSpoke(); // keep filtering echo of the cut-off reply
    abortRef.current?.abort();
    abortRef.current = null;
    if (onPhone()) stopNative(false, 'interrupt');
    else speechSynthesis.cancel();
    try {
      sourceRef.current?.stop();
    } catch {
      /* already stopped */
    }
    sourceRef.current = null;
  }, []);

  /** End a spoken turn: on phone with wakeWord ON, always return to WAKE instead of looping COMMAND. */
  const finishTurn = useCallback(
    (reason = 'tts_done') => {
      if (onPhone() && settingsRef.current.wakeWord) {
        const from = phaseRef.current === 'speaking' ? 'SPEAKING' : 'COMMAND';
        wakeTurnRef.current = false;
        phoneEarsRef.current = false;
        manualTapRef.current = false;
        go('idle');
        const line = `state:${from}->WAKE (${reason})`;
        console.info(line);
        setTapDebug(line);
        void resumeWakeWord(reason).catch((e) => {
          const msg = e instanceof Error ? e.message : String(e);
          console.error('[ultron] resumeWakeWord failed:', msg);
          setWakeBridge(`Bridge ERR: ${msg}`);
        });
        return;
      }
      resume();
    },
    [go, resume],
  );

  // ------------------------------------------------------------- conversation
  const respond = useCallback(
    async (text: string, spoken = false) => {
      const runId = ++runIdRef.current;
      const abort = new AbortController();
      abortRef.current = abort;
      const s = settingsRef.current;
      orbRef.current.effort = 'easy';
      orbRef.current.tools = 0;
      go('thinking');
      say({ role: 'user', text });
      if (LEARN_VOICE.test(text)) setTour(VOICE);

      const view = onPhone() ? cameraCommand(text, camRef.current) : null;
      if (view) {
        setVision(view !== 'off');
        if (view !== 'on' && view !== 'off') setCam(view);
        abortRef.current = null;
        return resume();
      }
      if (onPhone() && /^\W*(start |open |turn on )?pilot( mode)?( on)?\W*$/i.test(text)) {
        if (!flyingRef.current) tapPilot();
        abortRef.current = null;
        return go('idle');
      }
      const source: 'mic' | 'typed' = spoken ? 'mic' : 'typed';
      const prevUserText = [...historyRef.current].reverse().find((m) => m.role === 'user')?.content || '';
      const local = onPhone() ? await routeLocalCommand(text, prevUserText, source) : null;
      if (runId !== runIdRef.current) return;
      if (local?.log) {
        console.info(local.log);
        setTapDebug(local.log);
      }
      if (onPhone() && source === 'mic') {
        void getLocalActivityLog().then(setLocalActivity);
      }
      if (local?.handled && local.intent === 'tool_briefing') {
        const briefing = await getDailyBriefingDual();
        if (runId !== runIdRef.current) return;
        say({ role: 'ultron', text: toDisplayMalayalam(briefing.text) });
        void getLocalActivityLog().then(setLocalActivity);
        go('speaking');
        await playBrowser(briefing.speech || briefing.text, runId);
        if (runId !== runIdRef.current) return;
        abortRef.current = null;
        return finishTurn('tts_done');
      }
      if (local?.handled && local.reply) {
        if (
          local.intent?.startsWith('tool_reminder') ||
          local.intent?.startsWith('tool_wakeup') ||
          local.intent?.startsWith('tool_alarm') ||
          local.intent?.startsWith('tool_memory') ||
          local.intent?.startsWith('tool_expense') ||
          local.intent?.startsWith('tool_income') ||
          local.intent?.startsWith('tool_balance') ||
          local.intent?.startsWith('tool_account_balance') ||
          local.intent?.startsWith('tool_kadam') ||
          local.intent?.startsWith('tool_timer')
        ) {
          void getWakeStatus().then((st) => setWakeStatus(st)).catch(() => undefined);
          void getLocalActivityLog().then(setLocalActivity);
          if (local.intent?.startsWith('tool_timer')) refreshTimer();
          if (
            local.intent?.startsWith('tool_expense') ||
            local.intent?.startsWith('tool_income') ||
            local.intent?.startsWith('tool_account_balance') ||
            local.intent?.startsWith('tool_kadam')
          ) {
            setExpenseRefreshKey((k) => k + 1);
          }
        }
        say({ role: 'ultron', text: toDisplayMalayalam(local.reply) });
        go('speaking');
        await playBrowser(local.speechReply || local.reply, runId);
        if (runId !== runIdRef.current) return;
        abortRef.current = null;
        if (local.intent === 'tool_reminder_permission') {
          void requestExactAlarmPermission().catch((e) => {
            const msg = e instanceof Error ? e.message : String(e);
            console.warn('[ultron] requestExactAlarmPermission failed:', msg);
          });
        } else if (local.intent === 'tool_reminder' || local.intent === 'tool_wakeup_alarm') {
          void getBatteryStatus()
            .then((b) => {
              if (!b?.ignoring) {
                return requestIgnoreBatteryOptimization().then((res) => setIgnoringBatteryOpt(!!res?.ignoring));
              }
              setIgnoringBatteryOpt(true);
            })
            .catch(() => undefined);
        }
        if (
          local.intent?.startsWith('tool_reminder') ||
          local.intent?.startsWith('tool_wakeup') ||
          local.intent?.startsWith('tool_alarm') ||
          local.intent?.startsWith('tool_memory')
        ) {
          void getWakeStatus().then((st) => setWakeStatus(st)).catch(() => undefined);
        }
        return finishTurn('tts_done');
      }
      // Deterministic media playback commands BEFORE LLM (incl. "YouTube keri X trailer kanikku", "cheyy", "yes", "open aakki").
      if (onPhone()) {
        const media = await planMediaCommand(text);
        if (runId !== runIdRef.current) return;
        if (media?.handled) {
          if (media.log) {
            console.info(media.log);
            setTapDebug(media.log);
          }
          if (media.notInstalled && media.confirmText) {
            say({ role: 'ultron', text: media.confirmText });
            recordConversationTurn(text, media.confirmText);
            go('speaking');
            await playBrowser(media.confirmText, runId);
            if (runId !== runIdRef.current) return;
            abortRef.current = null;
            return finishTurn('tts_done');
          }
          const launchRes = await launchMedia(media);
          if (runId !== runIdRef.current) return;
          if (launchRes.log) {
            console.info(launchRes.log);
            setTapDebug(launchRes.log);
          }
          void getLocalActivityLog().then(setLocalActivity);
          if (!launchRes.launched || !launchRes.foregroundConfirmed) {
            if (launchRes.log) say({ role: 'system', text: launchRes.log });
            if (launchRes.needsOverlayPermission) {
              say({ role: 'system', text: 'Overlay permission needed for background app launch (Settings → Allow overlay launch).' });
            }
          }
          const replyText = launchRes.spokenText || (launchRes.launched && launchRes.foregroundConfirmed ? 'play cheyyunnu.' : 'Failed to open media.');
          say({ role: 'ultron', text: replyText });
          recordConversationTurn(text, replyText);
          void getWakeStatus().then((st) => setWakeStatus(st)).catch(() => undefined);
          go('speaking');
          await playBrowser(replyText, runId);
          if (runId !== runIdRef.current) return;
          abortRef.current = null;
          return finishTurn('tts_done');
        }
      }
      const command = onPhone() ? parseCommand(text, isSynced()) : null;
      const did = (onPhone() && !isSynced() && memoryCommand(text)) || (command && (await runCommand(command)));
      if (runId !== runIdRef.current) return;
      if (did) {
        say({ role: 'ultron', text: did });
        go('speaking');
        await playBrowser(did, runId);
        if (runId !== runIdRef.current) return;
        abortRef.current = null;
        return finishTurn('tts_done');
      }
      if (onPhone() && flyingRef.current) {
        const said = await fly(text, loadLink(), abort.signal);
        if (runId !== runIdRef.current) return;
        say({ role: 'ultron', text: said });
        go('speaking');
        await playBrowser(said, runId);
        if (runId !== runIdRef.current) return;
        abortRef.current = null;
        return finishTurn('tts_done');
      }
      if (NEW_CHAT.test(text)) {
        historyRef.current = [];
        currentTopicRef.current = '';
        replyRef.current = '';
        localStorage.setItem(FRESH_KEY, String(Date.now() / 1000));
        try {
          localStorage.removeItem(TOPIC_KEY);
        } catch {
          /* ignore */
        }
        if (onPhone()) clearConversationContext();
        say({ role: 'ultron', text: 'Fresh start.' });
        abortRef.current = null;
        return finishTurn('tts_done');
      }
      // On phone, pull any turns taken on the lock screen (WakeWordService) so follow-ups stay seamless.
      if (onPhone()) {
        const nativeCtx = await getConversationContext();
        if (runId !== runIdRef.current) return;
        if (!historyRef.current.length && nativeCtx.history.length) {
          historyRef.current = nativeCtx.history.slice(-HISTORY_LIMIT);
        }
        if (!currentTopicRef.current && nativeCtx.currentTopic) {
          currentTopicRef.current = nativeCtx.currentTopic;
        }
      }
      // Keep current_topic updated whenever the user switches to a new non-follow-up topic.
      const shortCmd = isShortCommandText(text);
      const wantsDetailed = isDetailedRequestText(text);
      const isLatestQuery = isLatestNewsOrTrailerText(text);
      const isWeatherQuery = isWeatherQueryText(text);
      const isNewsQuery = isNewsQueryText(text);
      const isFollowUp = isFollowUpText(text);
      const savedLookup = isFollowUp ? getLastLookup() : { topic: '', results: '' };
      if (isFollowUp && !currentTopicRef.current && savedLookup.topic) {
        currentTopicRef.current = savedLookup.topic;
      }
      const isLongUpdate = isNewsQuery || isWeatherQuery || (isFollowUp && !!savedLookup.results);
      if (!isFollowUp && !shortCmd) {
        const extracted = extractTopicText(text);
        if (extracted) {
          currentTopicRef.current = extracted;
          try {
            localStorage.setItem(TOPIC_KEY, extracted);
          } catch {
            /* ignore */
          }
        }
      }
      const topicNote = buildTopicNote(currentTopicRef.current, text);
      // The last reply was cut off by this question: keep what it said, so the model
      // knows that turn happened (otherwise it redoes old requests).
      const h = historyRef.current;
      if (h.length && h[h.length - 1].role === 'user')
        h.push({ role: 'assistant', content: `${replyRef.current} (cut off: the user spoke again)`.trim() });
      replyRef.current = '';
      historyRef.current.push({ role: 'user', content: text });
      // A worked example pins the persona harder than the system prompt alone:
      // Nemotron otherwise falls back to "I'm a model trained by NVIDIA".
      const persona = [
        { role: 'user', content: 'Who are you, and are you Nemotron or made by NVIDIA?' },
        { role: 'assistant', content: `I am Ultron, ${s.callMe || 'sir'}, an Artificial Intelligence created by your creator.` },
      ];
      // Inject persistent long-term memory every turn on phone (both standalone and synced).
      const longTermMem = onPhone() ? await getLongTermMemoryPrompt() : null;
      if (runId !== runIdRef.current) return;
      // Always fetch real headlines/data first for Kochi news, varthakal, traffic, weather, and any latest/current question.
      const matchedSkill = onPhone() ? wants(text) : null;
      const needWebFacts = onPhone() && (!isSynced() || isLatestQuery || isNewsQuery || isWeatherQuery || !!matchedSkill);
      const fetchedWeb = needWebFacts && !isFollowUp ? await fetchFactsResult(text, abort.signal) : null;
      if (runId !== runIdRef.current) return;
      if (fetchedWeb && fetchedWeb.matched && !fetchedWeb.ok && (fetchedWeb.kind === 'news' || isNewsQuery)) {
        const failDisplay = 'ന്യൂസ് കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?';
        const failSpeech = 'ന്യൂസ് കിട്ടിയില്ല, വീണ്ടും നോക്കട്ടെ?';
        say({ role: 'ultron', text: failDisplay });
        historyRef.current.push({ role: 'assistant', content: failDisplay });
        if (onPhone()) recordConversationTurn(text, failDisplay);
        go('speaking');
        await playBrowser(failSpeech, runId);
        if (runId !== runIdRef.current) return;
        abortRef.current = null;
        return finishTurn('tts_done');
      }
      const savedFollowUpNote =
        isFollowUp && savedLookup.results
          ? ` Previously fetched results for "${savedLookup.topic || currentTopicRef.current}":\n${savedLookup.results}\nExpand and continue on this EXACT same topic as raw JSON {"display":"<proper Malayalam script>","speech":"<same text in proper Malayalam script with numbers as Malayalam words if helpful>"} without dropping it or asking "കൂടുതൽ വേണോ?".`
          : '';
      const known =
        (longTermMem?.prompt ? ` ${longTermMem.prompt}` : '') +
        (onPhone() && !isSynced() ? memoryNote() : '') +
        (fetchedWeb?.note ?? '') +
        savedFollowUpNote;
      if (runId !== runIdRef.current) return;
      const recentMessages = historyRef.current.slice(-HISTORY_LIMIT);
      const messages = [
        {
          role: 'system',
          content:
            systemPrompt(s, false, topicNote, shortCmd, wantsDetailed, isLatestQuery, isLongUpdate, isWeatherQuery, isNewsQuery) +
            known,
        },
        ...persona,
        ...recentMessages,
      ];

      // Sentences are voiced as soon as they complete, in order, so speech
      // starts long before the whole reply has been generated (plain mode).
      let playing: Promise<void> = Promise.resolve();
      // Phone away from the PC: no PC voice, so Android's own (playBrowser -> native).
      const engine = isSynced() ? s.engine : 'browser';
      const speak = (sentence: string) => {
        const clean = cleanForSpeech(sentence, s.creator);
        if (!/[a-z0-9\u0900-\u097f\u0d00-\u0d7f]/i.test(clean)) return; // Hindi- and Malayalam-only sentences are speech too
        const ttsText = isMalayalamReply(clean) || isMalayalamOrManglish(clean) ? toSpeechMalayalam(clean) : clean;
        const audio =
          engine === 'kokoro'
            ? synthesizeSpeech(ttsText, { voiceId: s.kokoroVoice, speed: s.rate, signal: abort.signal }).catch(() => null)
            : engine === 'ultron'
              ? ultronSpeech(ttsText, abort.signal).catch(() => null)
              : null;
        playing = playing.then(async () => {
          if (runId !== runIdRef.current) return;
          const blob = await audio;
          if (runId !== runIdRef.current) return;
          if (phaseRef.current !== 'speaking') go('speaking');
          if (engine !== 'browser' && blob) await playKokoro(blob, runId);
          else await playBrowser(ttsText, runId);
        });
      };

      let image = (visionRef.current && visionFrame.grab()) || null; // what the camera sees now
      // A phone's camera takes a moment to start: wait for it rather than answer without looking.
      for (let i = 0; i < 50 && !image && onPhone() && visionRef.current; i++) {
        await new Promise((r) => setTimeout(r, 200));
        if (runId !== runIdRef.current) return;
        image = visionFrame.grab();
      }
      const body = {
        model: s.model,
        messages,
        temperature: 0.6,
        max_tokens: isLongUpdate ? 2048 : shortCmd ? 300 : wantsDetailed ? 1400 : 600,
      };
      const routes: Array<[string, object, HeadersInit]> = !isSynced()
        ? [] // the phone's own brains answer below
        : onPhone()
          ? [[`${hub()}/v1/chat/completions`, { ...body, model: LOCAL_MODEL }, authHeaders()]] // /omni is the PC's dev proxy only
          : s.model === LOCAL_MODEL
          ? [['/v1/chat/completions', body, authHeaders()]]
          : [
              // reasoning_effort none: Nemotron otherwise "thinks" silently first
              // (~1.7s vs 0.6s to first word); every combo model accepts it.
              ['/omni/v1/chat/completions', { ...body, model: import.meta.env.VITE_ULTRON_CLOUD_MODEL || 'ultron-free', reasoning_effort: 'none' }, {}],
              // ponytail: local fallback only if the cloud fails before the first token.
              ['/v1/chat/completions', { ...body, model: LOCAL_MODEL }, authHeaders()],
            ];

      const alone = isSynced()
        ? []
        : phoneRoutes(loadLink(), pcKeys(), messages, image, (await gemmaState()).state === 'ready', { temperature: body.temperature, max_tokens: body.max_tokens });
      if (runId !== runIdRef.current) return;
      if (!isSynced() && !alone.length) {
        historyRef.current.pop();
        say({ role: 'system', text: 'ആദ്യം ഒരു ബ്രെയിൻ ചേർക്കുക: PC ലിങ്ക് ചെയ്യൂ, ഒരു സൗജന്യ AI key ചേർക്കൂ, അല്ലെങ്കിൽ ഈ ഫോണിൽ Gemma ഉപയോഗിക്കൂ.' });
        setSetup('start');
        abortRef.current = null;
        return finishTurn('tts_done');
      }

      let full = '';
      let pending = '';
      let jsonMode = false;
      let streamedAnySpeech = false;
      say({ role: 'ultron', text: '' });
      // Show proper Malayalam script on screen; keep TTS strictly on the Malayalam `speech` field.
      const feed = (delta: string) => {
        full += delta;
        pending += delta;
        const tStart = full.trimStart();
        if (!streamedAnySpeech && (tStart.startsWith('{') || tStart.startsWith('```') || (tStart.length < 4 && !/[a-zA-Z0-9\u0D00-\u0D7F]/.test(tStart)))) {
          jsonMode = true;
        }
        if (jsonMode) {
          const partialDisplay = extractPartialDisplay(full);
          const displayShown = partialDisplay ? toDisplayMalayalam(cleanForSpeech(partialDisplay, s.creator)) : '';
          replyRef.current = displayShown;
          if (displayShown) {
            setLog((l) => [...l.slice(0, -1), { role: 'ultron', text: displayShown }]);
          }
          return;
        }
        const shown = cleanForSpeech(full, s.creator);
        const displayShown = toDisplayMalayalam(shown);
        spokenRef.current = shown;
        replyRef.current = displayShown;
        setLog((l) => [...l.slice(0, -1), { role: 'ultron', text: displayShown }]);
        // Wait until we are confident the reply is plain text (not delayed JSON) before streaming TTS.
        if (tStart.length >= 12) {
          let m: RegExpMatchArray | null;
          while ((m = pending.match(/^([\s\S]*?[.!?…।])(\s+)/))) {
            streamedAnySpeech = true;
            speak(m[1]);
            pending = pending.slice(m[0].length);
          }
        }
      };
      // The brain adds live data, Gmail, PC control, memory and reminders,
      // streamed so speech starts on the first sentence. If it fails before
      // answering, we fall back to plain streaming chat below.
      if (s.model !== LOCAL_MODEL && isSynced()) {
        try {
          const r = await fetch(hub() + '/v1/ultron/reply/stream', {
            method: 'POST',
            headers: authHeaders({ 'Content-Type': 'application/json' }),
            // events: status frames (effort, tool use) for the orb, mixed into the text
            body: JSON.stringify({
              conversation_id: 'voice',
              spoken, // heard, not typed: answering a pending action needs a voice match
              messages,
              events: true,
              image: image || undefined,
            }),
            signal: abort.signal,
          });
          if (!r.ok || !r.body) throw new Error(`brain ${r.status}`);
          const reader = r.body.getReader();
          const dec = new TextDecoder();
          let partial = '';
          const onEvent = (ev: OrbEvent) => {
            if (runId !== runIdRef.current) return;
            const o = orbRef.current;
            if (ev.type === 'effort') o.effort = ev.level;
            else if (ev.type === 'tool') {
              o.tools = Math.max(0, o.tools + (ev.phase === 'start' ? 1 : -1));
              // Ultron is about to drive the PC: shrink the camera to a floating window.
              if (ev.phase === 'start' && visionRef.current && /^(browser_|desktop_|open_app|open_website)/.test(ev.name))
                visionMini.current?.();
            }
            else if (ev.type === 'error') orbBeat('errorAt');
          };
          for (;;) {
            const { done, value } = await reader.read();
            if (done) break;
            const { text: chunk, events, rest } = splitStatusFrames(partial + dec.decode(value, { stream: true }));
            partial = rest;
            events.forEach(onEvent);
            if (chunk) feed(chunk);
          }
        } catch {
          if (runId !== runIdRef.current) return;
        } finally {
          orbRef.current.tools = 0;
          pollRef.current?.(); // "vision mode" and similar commands show at once
        }
      }
      for (const [url, req, headers] of full ? [] : routes) {
        try {
          for await (const { delta } of streamTokens(url, req, abort.signal, headers)) feed(delta);
          break;
        } catch (e) {
          if (runId !== runIdRef.current) return;
          if (full) break; // never splice a reply from two models
          // Insert the notice above the (still empty) reply line that deltas fill.
          const note: Line = { role: 'system', text: `Cloud unavailable, using local model (${(e as Error).message}).` };
          setLog((l) => [...l.slice(0, -1), note, l[l.length - 1]]);
        }
      }
      // Phone without the PC: each of its brains in turn, until one answers.
      const reasons: string[] = [];
      for (const route of alone) {
        setLocal(route.name === 'Gemma');
        try {
          // Gemma gets the short rules and no worked example: every word costs it time.
          const asked = route.name === 'Gemma'
            ? [{ role: 'system', content: systemPrompt(s, true, topicNote, shortCmd, wantsDetailed, isLatestQuery, isLongUpdate, isWeatherQuery, isNewsQuery) + known }, ...recentMessages]
            : messages;
          for await (const delta of answer(route, asked, image, abort.signal)) {
            if (runId !== runIdRef.current) return;
            feed(delta);
          }
          if (full) break;
          reasons.push(`${route.name} had no answer.`);
        } catch (e) {
          if (runId !== runIdRef.current) return;
          if (full) break; // never splice a reply from two models
          reasons.push(why(route.name, e));
        }
      }
      if (image && reasons.length && !loadLink().google) reasons.push('A free Google key helps with photos: Settings, Set up Ultron’s brain.');
      if (alone.length && !full)
        setLog((l) => [...l.slice(0, -1), { role: 'system', text: [...new Set(reasons)].join(' ') }, l[l.length - 1]]);
      if (!full && runId === runIdRef.current) {
        // An empty answer means the server heard Ultron's own voice (from this or the
        // desktop app) and dropped it: take the misheard line back out, quietly.
        // (Real failures never come back empty: they say sorry or use the local model.)
        historyRef.current.pop();
        if (!isSynced()) setLog((l) => l.slice(0, -1)); // standalone: keep the note saying why
        else setLog((l) => [...l.slice(0, -2), { role: 'system', text: `Ignored “${text}” (my own voice).` }]);
      }

      let finalDisplayText = '';
      if (full && runId === runIdRef.current) {
        const evasiveRe = /(?:check|visit|open|go to)\s+(?:the\s+)?(?:manorama|indian\s+express|mathrubhumi|onmanorama|website|google)/i;
        const dual = parseDualReply(full);
        let displayCandidate = cleanForSpeech(dual.display, s.creator);
        let speechCandidate = cleanForSpeech(dual.speech, s.creator);
        if (fetchedWeb && fetchedWeb.ok && fetchedWeb.items.length > 0 && evasiveRe.test(displayCandidate)) {
          const fallbackRaw = `ഇന്നത്തെ അപ്ഡേറ്റ് ഇതാണ്: ${fetchedWeb.items.slice(0, 4).join('. ')}`;
          displayCandidate = fallbackRaw;
          speechCandidate = toSpeechMalayalam(fallbackRaw);
        }
        const displayFinal = toDisplayMalayalam(displayCandidate);
        const needsMlSpeech = isMalayalamReply(displayFinal) || isMalayalamOrManglish(displayFinal) || hasMalayalamScript(speechCandidate);
        const speechFinal = needsMlSpeech
          ? toSpeechMalayalam(speechCandidate || displayFinal)
          : (speechCandidate || displayFinal);
        finalDisplayText = displayFinal;
        replyRef.current = displayFinal;
        spokenRef.current = speechFinal;
        setLog((l) => (l.length && l[l.length - 1].role === 'ultron' ? [...l.slice(0, -1), { role: 'ultron', text: displayFinal }] : l));
        if (jsonMode || !streamedAnySpeech) {
          speak(speechFinal);
        } else if (pending.trim()) {
          speak(pending);
        }
      } else if (pending.trim()) {
        speak(pending);
      }
      await playing;

      if (runId !== runIdRef.current) return;
      if (finalDisplayText) {
        full = finalDisplayText;
        orbBeat('doneAt');
      }
      orbRef.current.effort = 'easy';
      // History goes back to the cloud without the creator's name, preserving Malayalam script.
      const historyText = toDisplayMalayalam(cleanForSpeech(full).trim());
      if (historyText) {
        historyRef.current.push({ role: 'assistant', content: historyText });
        if (historyRef.current.length > HISTORY_LIMIT * 2) {
          historyRef.current = historyRef.current.slice(-HISTORY_LIMIT);
        }
        if (onPhone()) recordConversationTurn(text, historyText);
      }
      if (full) void logTurn(text, historyText); // PC and phone share it
      awakeRef.current = Date.now() + FOLLOW_UP_MS;
      markSpoke();
      setAwakeUntil(awakeRef.current);
      abortRef.current = null;
      finishTurn('tts_done');
    },
    [finishTurn, go, orbBeat, playBrowser, playKokoro, resume, say],
  );

  /** Speak a server event (fired reminder, morning brief) without asking the model. */
  const announce = useCallback(
    async (text: string) => {
      const runId = ++runIdRef.current;
      const s = settingsRef.current;
      const dual = parseDualReply(text);
      const displayShown = toDisplayMalayalam(cleanForSpeech(dual.display, s.creator));
      const speechShown = isMalayalamReply(displayShown) || isMalayalamOrManglish(displayShown) || hasMalayalamScript(dual.speech)
        ? toSpeechMalayalam(cleanForSpeech(dual.speech || displayShown, s.creator))
        : cleanForSpeech(dual.speech || displayShown, s.creator);
      say({ role: 'ultron', text: displayShown });
      spokenRef.current = speechShown;
      go('speaking');
      for (const part of speechShown.match(/[^.!?…।]+[.!?…।]*\s*/g) || [speechShown]) {
        if (runId !== runIdRef.current) return;
        if (s.engine !== 'browser') {
          const blob = await (s.engine === 'ultron'
            ? ultronSpeech(part)
            : synthesizeSpeech(part, { voiceId: s.kokoroVoice, speed: s.rate })).catch(() => null);
          if (blob) await playKokoro(blob, runId);
          else await playBrowser(part, runId);
        } else await playBrowser(part, runId);
      }
      markSpoke();
      if (runId === runIdRef.current) finishTurn('tts_done');
    },
    [finishTurn, go, playBrowser, playKokoro, say],
  );

  // Reminders and the morning brief. While this page is listening it speaks
  // them and the background desktop app keeps its mic off (no double answers).
  useEffect(() => {
    const tick = () => {
      // While the setup records your voice the desktop app must not answer it either.
      const listening = streamRef.current || tourRef.current !== null ? 1 : 0;
      fetch(`${hub()}/v1/ultron/events?client=hud&listening=${listening}`, { headers: authHeaders() })
        .then((r) => (r.ok ? r.json() : null))
        .then((d) => {
          if (!onPhone() && (d?.look === 'humanoid' || d?.look === 'orb')) setLookState(d.look);
          setPilot(d?.pilot_on ? d.pilot_status || 'ready' : '');
          // "learn my voice" said to the desktop app: open the voice setup here
          const at = d?.voice_setup_at ?? 0;
          if (voiceSetupSeen.current >= 0 && at > voiceSetupSeen.current) setTour(VOICE);
          voiceSetupSeen.current = at;
          // "vision mode" / "exit vision mode", said here or to the desktop app
          const va = d?.vision_at ?? 0;
          // (the PC never opens the phone's camera: the phone hears its own commands)
          if (!onPhone() && visionSeen.current >= 0 && va > visionSeen.current) setVision(!!d?.vision_on);
          visionSeen.current = va;
          for (const ev of d?.events ?? []) {
            if (phaseRef.current === 'idle' || phaseRef.current === 'listening') void announce(ev.text);
            else say({ role: 'system', text: ev.text });
          }
        })
        .catch(() => undefined);
    };
    pollRef.current = tick;
    tick(); // at once, so the saved look (orb or humanoid) shows on open
    const id = setInterval(tick, 4000);
    return () => clearInterval(id);
  }, [announce, say]);

  const playWakeChime = useCallback(() => {
    try {
      const AudioCtx = window.AudioContext || (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
      if (!AudioCtx) return;
      const ctx = ctxRef.current ?? new AudioCtx();
      ctxRef.current = ctx;
      if (ctx.state === 'suspended') void ctx.resume().catch(() => undefined);
      const now = ctx.currentTime;
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = 'sine';
      osc.frequency.setValueAtTime(587.33, now);
      osc.frequency.exponentialRampToValueAtTime(880, now + 0.09);
      gain.gain.setValueAtTime(0.0001, now);
      gain.gain.exponentialRampToValueAtTime(0.14, now + 0.02);
      gain.gain.exponentialRampToValueAtTime(0.0001, now + 0.18);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start(now);
      osc.stop(now + 0.19);
    } catch {
      /* chime is best-effort */
    }
  }, []);

  /** Shared by both ears: filter noise, apply the wake word (never for manual mic tap), then answer. */
  const handleHeard = useCallback(
    async (raw: string, manualTap = false) => {
      const said = raw.trim();
      const effectiveManualTap = manualTap || manualTapRef.current;
      const awake = Date.now() < awakeRef.current;
      console.info('[ultron] heard:', JSON.stringify(said), { manualTap: effectiveManualTap, awake, wakeWord: settingsRef.current.wakeWord });
      // Always listening: speaking over Ultron interrupts it (echo of its own
      // voice was already filtered out by the recognizer).
      if (phaseRef.current === 'thinking' || phaseRef.current === 'speaking') {
        if (!settingsRef.current.bargeIn) return;
        // Only you stop it: a stop word, or words that are mostly not its own.
        if (!STOP_WORDS.test(said) && !isBargeIn(said, spokenRef.current)) return;
        interrupt();
      }
      // "stop" / "wait" just silences Ultron (already done above); no reply.
      if (STOP_WORDS.test(said)) return finishTurn('manual_stop');

      const decision = resolveHeardCommand({
        raw: said,
        wakeWordEnabled: settingsRef.current.wakeWord,
        awake,
        manualTap: effectiveManualTap,
      });
      if (decision.log) {
        console.info(decision.log, { raw: said, stripped: decision.action === 'accept' ? !!decision.stripped : undefined });
        setTapDebug(decision.log);
      }

      if (decision.action === 'ignore') {
        if (said && decision.reason !== 'empty') {
          setLog((l) => [...l, { role: 'system', text: `Ignored “${said}” (${decision.reason}).` }]);
        }
        return resume();
      }

      if (decision.action === 'wake_only') {
        manualTapRef.current = false;
        awakeRef.current = Date.now() + FOLLOW_UP_MS;
        setAwakeUntil(awakeRef.current);
        emptyListenCountRef.current = 0;
        orbBeat('wakeAt');
        playWakeChime();
        if (listenRetryTimerRef.current !== null) {
          window.clearTimeout(listenRetryTimerRef.current);
          listenRetryTimerRef.current = null;
        }
        if (onPhone()) {
          listenRetryTimerRef.current = window.setTimeout(() => {
            listenRetryTimerRef.current = null;
            if (phoneEarsRef.current && phaseRef.current === 'listening') resumeRef.current('ml-IN');
          }, 220);
        } else {
          resume();
        }
        return;
      }

      manualTapRef.current = false;
      if (decision.stripped && !awake) orbBeat('wakeAt');
      if (effectiveManualTap) console.info('MIC direct:', decision.command);
      await respond(decision.command, true);
    },
    [finishTurn, interrupt, orbBeat, playWakeChime, respond, resume],
  );
  heardRef.current = (said, fromMic) => void handleHeard(said, fromMic);
  bargeRef.current = () => {
    interrupt();
    resume();
  };

  const finishUtterance = useCallback(async () => {
    go('thinking');
    const blob = await stopRecorder();
    console.info('[ultron] utterance recorded:', blob?.size ?? 0, 'bytes');
    if (!blob || blob.size < 2000) return resume();
    try {
      // Only the owner's voice gets answered here too (a no-op until a voice is learned).
      const [{ text }, owner] = await Promise.all([transcribeAudio(blob, 'utterance.webm'), isOwnerBlob(blob)]);
      const said = (text || '').trim();
      if (said && !owner.owner && !STOP_WORDS.test(said)) {
        say({ role: 'system', text: ignoredNote(said, owner) });
        return resume();
      }
      await handleHeard(text || '', manualTapRef.current);
    } catch (e) {
      orbBeat('errorAt');
      say({ role: 'system', text: `Didn't catch that: ${(e as Error).message}` });
      resume();
    }
  }, [go, handleHeard, orbBeat, resume, say, stopRecorder]);

  // ---------------------------------------------------------------- session
  const startMic = useCallback(async () => {
    try {
      const stream = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true },
      });
      const ctx = ctxRef.current ?? new AudioContext();
      ctxRef.current = ctx;
      await ctx.resume().catch(() => undefined); // created suspended in some browsers
      const mic = ctx.createAnalyser();
      mic.fftSize = 1024;
      const src = ctx.createMediaStreamSource(stream);
      src.connect(mic);
      // Keep the last 20 s of raw mic audio, so the voice check gets exactly the
      // sentence the browser ears heard. ponytail: ScriptProcessor is deprecated but
      // needs no extra worklet file; AudioWorklet if browsers ever drop it.
      const tap = ctx.createScriptProcessor(4096, 1, 1);
      const mute = ctx.createGain();
      mute.gain.value = 0;
      const ring: Ring = {
        buf: new Float32Array(ctx.sampleRate * 20),
        pos: 0,
        rate: ctx.sampleRate,
        stop: () => (src.disconnect(), tap.disconnect()),
      };
      tap.onaudioprocess = (e) => {
        const x = e.inputBuffer.getChannelData(0);
        for (let i = 0; i < x.length; i++) ring.buf[(ring.pos + i) % ring.buf.length] = x[i];
        ring.pos += x.length;
      };
      src.connect(tap);
      tap.connect(mute);
      mute.connect(ctx.destination);
      pcmRef.current?.stop();
      pcmRef.current = ring;
      streamRef.current = stream;
      micAnalyserRef.current = mic;
      vadRef.current.floor = 0.01;
      if (phaseRef.current === 'idle') resume();
    } catch (e) {
      orbBeat('errorAt');
      say({ role: 'system', text: `Microphone unavailable: ${(e as Error).message}` });
    }
  }, [orbBeat, resume, say]);

  const stopMic = useCallback(() => {
    void stopRecorder();
    streamRef.current?.getTracks().forEach((t) => t.stop());
    streamRef.current = null;
    pcmRef.current?.stop();
    pcmRef.current = null;
    micAnalyserRef.current = null;
    if (phaseRef.current === 'listening') go('idle');
  }, [go, stopRecorder]);

  const shutdown = useCallback(() => {
    interrupt();
    stopMic();
    void ctxRef.current?.close();
    ctxRef.current = null;
    outAnalyserRef.current = null;
    go('idle');
  }, [go, interrupt, stopMic]);

  /** Core / Space: start listening, stop listening, or interrupt a reply. */
  const onCore = useCallback(() => {
    const p = phaseRef.current;
    if (p === 'thinking' || p === 'speaking') {
      if (onPhone() && settingsRef.current.wakeWord) {
        phoneEarsRef.current = false;
        wakeTurnRef.current = false;
        manualTapRef.current = false;
        const from = p === 'speaking' ? 'SPEAKING' : 'COMMAND';
        const line = `state:${from}->WAKE (manual_stop)`;
        console.info(line);
        setTapDebug(line);
        interrupt();
        stopNative(true, 'manual_stop');
        go('idle');
      } else {
        manualTapRef.current = true;
        setTapDebug('tap:manual gate:skipped');
        interrupt();
        resume();
      }
    } else if (onPhone()) {
      const next = !phoneEarsRef.current;
      phoneEarsRef.current = next;
      wakeTurnRef.current = false;
      manualTapRef.current = next;
      if (next) {
        setTapDebug('tap:manual gate:skipped');
        console.info('tap:manual gate:skipped (mic tap)');
        resume();
      } else {
        if (listenRetryTimerRef.current !== null) {
          window.clearTimeout(listenRetryTimerRef.current);
          listenRetryTimerRef.current = null;
        }
        emptyListenCountRef.current = 0;
        const line = 'state:COMMAND->WAKE (manual_stop)';
        console.info(line);
        setTapDebug(line);
        stopNative(settingsRef.current.wakeWord, 'manual_stop');
        go('idle');
      }
    } else if (streamRef.current) {
      manualTapRef.current = false;
      stopMic();
    } else {
      manualTapRef.current = true;
      setTapDebug('tap:manual gate:skipped');
      console.info('tap:manual gate:skipped (mic tap)');
      void startMic();
    }
  }, [go, interrupt, resume, startMic, stopMic]);

  const ask = (t: string) => {
    interrupt();
    void stopRecorder();
    void respond(t);
  };
  const openExpensesWithSpeech = () => {
    if (onPhone()) {
      setShowSettings(false);
      setShowExpensePage(true);
      setExpenseRefreshKey((k) => k + 1);
    } else {
      setShowExpenses(true);
      return;
    }
    void getExpenseSpokenSummaryDual().then((summary) => {
      if (!summary.text && !summary.speech) return;
      const displayText = toDisplayMalayalam(summary.text || summary.speech);
      const speechText = toSpeechMalayalam(summary.speech || summary.text);
      say({ role: 'ultron', text: displayText });
      go('speaking');
      void speakNative(speechText, 'ml-IN')
        .catch(() => undefined)
        .finally(() => finishTurn('tts_done'));
    });
  };
  const sendTyped = (e: React.FormEvent) => {
    e.preventDefault();
    const t = draft.trim();
    if (!t || t.startsWith('/')) return; // "/" only filters the tool menu
    setDraft('');
    setToolMenu(false);
    ask(t);
  };
  const savePhoneLink = (l: PhoneLink) => {
    setPhoneLink(l);
    saveLink(l);
    void relink();
  };
  // Gemma takes a while to load: start that now if it is the one that will answer.
  useEffect(() => {
    if (link !== 'standalone' || setup) return;
    const warm = () => void warmGemma(loadLink());
    warm();
    window.addEventListener('offline', warm);
    return () => window.removeEventListener('offline', warm);
  }, [link, setup]);
  useBack(onPhone() && (!!pilotCard || support || vision || !!sheet || showSettings || scan || !!setup), () =>
    support
      ? closeSupport()
      : pilotCard
        ? setPilotCard(null)
        : scan
          ? setScan(false)
          : setup === 'start'
            ? closeSetup()
            : setup
              ? setSetup('start')
              : showSettings
                ? settingsSection
                  ? backToSettingsHome()
                  : setShowSettings(false)
                : sheet
                  ? setSheet(null)
                  : setVision(false),
  );

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const typing = (e.target as HTMLElement)?.closest('input, textarea, select, .jv-tools, .jv-toolbtn');
      if (e.code === 'Space' && !typing) {
        e.preventDefault();
        onCore();
      } else if (e.key === 'Escape') {
        if (toolsOpen) {
          setToolMenu(false);
          if (draft.startsWith('/')) setDraft('');
        } else if (showSettings) {
          if (settingsSection) backToSettingsHome();
          else setShowSettings(false);
        } else if (actions) setActions(null);
        else {
          shutdown();
          navigate('/');
        }
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [actions, draft, navigate, onCore, settingsSection, showSettings, shutdown, toolsOpen]);

  useEffect(() => () => shutdown(), [shutdown]);
  // The setup's sentences start with "Ultron": don't answer them.
  useEffect(() => {
    if (tour !== null) {
      interrupt();
      stopMic();
    }
  }, [tour, interrupt, stopMic]);

  // Hands-free mode: auto-start listening once per session (and after the tour closes),
  // without overriding an explicit manual mute/stop later in the same session.
  const autoListenAttemptedRef = useRef(false);
  const toggleHandsFree = (next: boolean) => {
    update({ autoListen: next });
    if (!next) {
      autoListenAttemptedRef.current = false;
      if (streamRef.current || phoneEarsRef.current) stopMic();
      return;
    }
    if (
      shouldAutoStartMic({
        autoListen: true,
        tourOpen: tour !== null,
        onPhone: onPhone(),
        alreadyAttempted: false,
        micActive: !!streamRef.current || phoneEarsRef.current,
      })
    ) {
      autoListenAttemptedRef.current = true;
      void startMic();
    }
  };
  useEffect(() => {
    if (!settings.autoListen) {
      autoListenAttemptedRef.current = false;
      return;
    }
    if (
      shouldAutoStartMic({
        autoListen: !!settings.autoListen,
        tourOpen: tour !== null,
        onPhone: onPhone(),
        alreadyAttempted: autoListenAttemptedRef.current,
        micActive: !!streamRef.current || phoneEarsRef.current,
      })
    ) {
      autoListenAttemptedRef.current = true;
      void startMic();
    }
  }, [settings.autoListen, tour, startMic]);

  const openBatteryOpt = useCallback(() => {
    if (!onPhone()) return;
    void requestIgnoreBatteryOptimization()
      .then((res) => setIgnoringBatteryOpt(!!res?.ignoring))
      .catch((e) => {
        const msg = e instanceof Error ? e.message : String(e);
        console.warn('[ultron] requestIgnoreBatteryOptimization failed:', msg);
        setWakeBridge(`Bridge ERR: ${msg}`);
      });
  }, []);

  const openExactAlarm = useCallback(() => {
    if (!onPhone()) return;
    void requestExactAlarmPermission()
      .then(() => getWakeStatus().then((st) => setWakeStatus(st)))
      .catch((e) => {
        const msg = e instanceof Error ? e.message : String(e);
        console.warn('[ultron] requestExactAlarmPermission failed:', msg);
        setWakeBridge(`Bridge ERR: ${msg}`);
      });
  }, []);

  const seenLockedChatIdsRef = useRef<Set<string>>(new Set());
  const flushLockedChat = useCallback(() => {
    if (!onPhone()) return;
    void consumeLockedChat().then((items) => {
      if (!items.length) return;
      const fresh: Line[] = [];
      for (const item of items) {
        if (!item?.id || !item?.text || seenLockedChatIdsRef.current.has(item.id)) continue;
        seenLockedChatIdsRef.current.add(item.id);
        fresh.push({ role: item.role === 'user' ? 'user' : item.role === 'system' ? 'system' : 'ultron', text: item.text, meta: item.time });
      }
      if (fresh.length) {
        setLog((l) => [...l, ...fresh].slice(-60));
      }
    });
  }, []);

  useEffect(() => {
    if (!onPhone()) return;
    const refresh = () => {
      void getBatteryStatus()
        .then((res) => setIgnoringBatteryOpt(!!res?.ignoring))
        .catch(() => undefined);
      // Load persisted reminderLog + exactAlarmGranted immediately even if wake is OFF.
      void getWakeStatus()
        .then((st) => setWakeStatus(st))
        .catch(() => undefined);
      flushLockedChat();
    };
    refresh();
    const onVis = () => {
      if (document.visibilityState === 'visible') refresh();
    };
    window.addEventListener('focus', refresh);
    document.addEventListener('visibilitychange', onVis);
    return () => {
      window.removeEventListener('focus', refresh);
      document.removeEventListener('visibilitychange', onVis);
    };
  }, [flushLockedChat]);

  const wakeToggleStartedRef = useRef(false);
  const toggleWakeWord = useCallback((next: boolean) => {
    update({ wakeWord: next });
    if (!onPhone()) return;
    if (!next) {
      wakeToggleStartedRef.current = false;
      lastWakeSeqRef.current = null;
      setWakeStatus(null);
      setWakeBridge('');
      setWakePollCount(0);
      void stopWakeWord().catch((e) => {
        const msg = e instanceof Error ? e.message : String(e);
        console.warn('[ultron] stopWakeWord failed:', msg);
        setWakeBridge(`Bridge ERR: ${msg}`);
      });
      return;
    }
    wakeToggleStartedRef.current = true;
    setWakePollCount(0);
    setWakeBridge('Bridge: calling start_wake...');
    setWakeStatus((prev) => ({
      enabled: true,
      running: prev?.running ?? false,
      paused: false,
      status: 'starting',
      debugState: 'Starting Vosk...',
      rmsDb: 0,
      rmsCount: 0,
      entryCount: prev?.entryCount ?? 0,
      startCalledCount: prev?.startCalledCount ?? 0,
      onMainThread: true,
      readyFired: prev?.readyFired ?? false,
      speechFired: prev?.speechFired ?? false,
      blockedReason: '',
      partialText: '',
      restartCount: prev?.restartCount ?? 0,
      lastHeard: prev?.lastHeard ?? '',
      lastError: '',
      langMode: 'vosk (offline)',
      screenAtWake: prev?.screenAtWake ?? 'n/a',
      lastWakeAlias: prev?.lastWakeAlias ?? '',
      lastCompare: prev?.lastCompare ?? '',
      wakeCount: prev?.wakeCount ?? 0,
      aliasCount: prev?.aliasCount ?? 0,
      ourGroupLoaded: prev?.ourGroupLoaded ?? false,
      grammarEnabled: prev?.grammarEnabled ?? false,
      aliasList: prev?.aliasList ?? '',
      ignoringBatteryOpt: prev?.ignoringBatteryOpt ?? ignoringBatteryOpt,
      permissionGranted: prev?.permissionGranted ?? true,
      notificationPermissionGranted: prev?.notificationPermissionGranted ?? true,
      wakeSeq: prev?.wakeSeq ?? 0,
      wakeText: prev?.wakeText ?? '',
      wakeState: prev?.wakeState ?? 'OFF',
      stateTrace: prev?.stateTrace ?? '',
      wakeOneShot: false,
      oneShotLog: '',
      exactAlarmGranted: prev?.exactAlarmGranted ?? false,
      reminderLog: prev?.reminderLog ?? '',
      wakeSensitivity: settingsRef.current.wakeSensitivity || 'medium',
      wakeScoreLog: prev?.wakeScoreLog ?? '',
    }));
    console.info('[ultron] toggleWakeWord ON -> calling startWakeWord(requestPermissions=true)');
    void startWakeWord(settingsRef.current.lang, true, settingsRef.current.wakeSensitivity || 'medium')
      .then((st) => {
        console.info('[ultron] startWakeWord ok:', st);
        setWakeBridge('Bridge: ok');
        setWakeStatus(st);
        setIgnoringBatteryOpt(!!st.ignoringBatteryOpt);
        if (lastWakeSeqRef.current === null) lastWakeSeqRef.current = st.wakeSeq;
      })
      .catch((e) => {
        const msg = e instanceof Error ? e.message : String(e);
        console.error('[ultron] toggleWakeWord startWakeWord failed:', msg);
        setWakeBridge(`Bridge ERR: ${msg}`);
      });
  }, [update, ignoringBatteryOpt]);

  const updateWakeSensitivity = useCallback(
    (level: WakeSensitivityLevel) => {
      update({ wakeSensitivity: level });
      const presetThr = level === 'low' ? 0.88 : level === 'high' ? 0.5 : 0.72;
      const optimisticLine = `wake:sens=${level} threshold=${presetThr.toFixed(2)}`;
      console.info(optimisticLine);
      setTapDebug(optimisticLine);
      if (!onPhone()) return;
      void setWakeSensitivity(level)
        .then((st) => {
          setWakeStatus(st);
          const actual = st.activeThreshold != null ? st.activeThreshold.toFixed(2) : presetThr.toFixed(2);
          const line = `wake:sens=${st.wakeSensitivity || level} threshold=${actual}`;
          console.info(line);
          setTapDebug(line);
        })
        .catch((e) => {
          const msg = e instanceof Error ? e.message : String(e);
          console.warn('[ultron] setWakeSensitivity failed:', msg);
        });
    },
    [update],
  );

  // Android: if wake word was already enabled, resume the Vosk foreground service WITHOUT
  // prompting for permissions at app start (permissions are only requested at toggle ON).
  useEffect(() => {
    if (!onPhone()) return;
    if (!settings.wakeWord) {
      wakeToggleStartedRef.current = false;
      lastWakeSeqRef.current = null;
      setWakeStatus(null);
      setWakeBridge('');
      setWakePollCount(0);
      void stopWakeWord().catch((e) => {
        const msg = e instanceof Error ? e.message : String(e);
        console.warn('[ultron] stopWakeWord failed:', msg);
      });
      return;
    }
    let cancelled = false;
    if (wakeToggleStartedRef.current) {
      wakeToggleStartedRef.current = false;
    } else {
      setWakeBridge('Bridge: calling start_wake...');
      void startWakeWord(settings.lang, false, settingsRef.current.wakeSensitivity || 'medium')
        .then((st) => {
          if (cancelled) return;
          console.info('[ultron] startWakeWord ok:', st);
          setWakeBridge('Bridge: ok');
          setWakeStatus(st);
          setIgnoringBatteryOpt(!!st.ignoringBatteryOpt);
          if (lastWakeSeqRef.current === null) lastWakeSeqRef.current = st.wakeSeq;
        })
        .catch((e) => {
          if (cancelled) return;
          const msg = e instanceof Error ? e.message : String(e);
          console.error('[ultron] startWakeWord failed:', msg);
          setWakeBridge(`Bridge ERR: ${msg}`);
        });
    }

    const id = window.setInterval(() => {
      void getWakeStatus()
        .then((st) => {
          if (cancelled) return;
          setWakePollCount((c) => c + 1);
          setWakeStatus(st);
          setIgnoringBatteryOpt(!!st.ignoringBatteryOpt);
          if ((st.lockedChatCount ?? 0) > 0) flushLockedChat();
          if (lastWakeSeqRef.current === null) {
            lastWakeSeqRef.current = st.wakeSeq;
            return;
          }
          if (st.wakeSeq > lastWakeSeqRef.current) {
            lastWakeSeqRef.current = st.wakeSeq;
            const isOneShot = !!st.wakeOneShot && !!st.wakeText?.trim();
            const raw = st.wakeText || '';
            const oneShotCmd = isOneShot ? raw.trim() : '';
            console.info('[ultron] native wake trigger:', { wakeSeq: st.wakeSeq, isOneShot, raw, oneShotLog: st.oneShotLog });
            awakeRef.current = Date.now() + FOLLOW_UP_MS;
            setAwakeUntil(awakeRef.current);
            orbBeat('wakeAt');
            wakeTurnRef.current = true;
            if (isOneShot) {
              manualTapRef.current = false;
              void respond(oneShotCmd, true);
            } else {
              emptyListenCountRef.current = 0;
              phoneEarsRef.current = true;
              resumeRef.current('ml-IN');
            }
          }
        })
        .catch((e) => {
          if (cancelled) return;
          const msg = e instanceof Error ? e.message : String(e);
          console.error('[ultron] getWakeStatus poll failed:', msg);
          setWakeBridge(`Bridge ERR: ${msg}`);
        });
    }, 250);

    return () => {
      cancelled = true;
      window.clearInterval(id);
    };
  }, [settings.wakeWord, settings.lang, orbBeat, respond]);

  useEffect(() => {
    const id = setInterval(() => setNow(new Date()), 1000);
    if (typeof speechSynthesis === 'undefined') return () => clearInterval(id); // Android WebView
    const loadVoices = () => setVoices(speechSynthesis.getVoices());
    loadVoices();
    speechSynthesis.addEventListener('voiceschanged', loadVoices);
    return () => {
      clearInterval(id);
      speechSynthesis.removeEventListener('voiceschanged', loadVoices);
    };
  }, []);

  useEffect(() => {
    logRef.current?.scrollTo({ top: logRef.current.scrollHeight });
  }, [log]);

  // ------------------------------------------------------- VAD + spectrum loop
  useEffect(() => {
    const canvas = canvasRef.current!;
    // The v3 neural orb needs WebGL2; without it (or if chosen in Settings) the classic web is drawn.
    const orb = settingsRef.current.orb === 'neural' ? NeuralOrb.create(canvas) : null;
    const g = orb ? null : canvas.getContext('2d');
    const buf = new Float32Array(1024);
    const mesh = orb ? null : makeMesh();
    const orbParams = new OrbParams();
    const orbDemo = new URLSearchParams(window.location.search).has('orbdemo'); // tour of every state
    let orbState: OrbState = 'idle';
    let orbSince = 0;
    let lastT = 0;
    let lastPhase = '';
    let raf = 0;

    const rms = (a: AnalyserNode | null) => {
      if (!a) return 0;
      a.getFloatTimeDomainData(buf);
      let s = 0;
      for (let i = 0; i < buf.length; i++) s += buf[i] * buf[i];
      return Math.sqrt(s / buf.length);
    };

    const frame = (t: number) => {
      cancelAnimationFrame(raf); // the background ticker may call this too
      raf = requestAnimationFrame(frame);
      const p = phaseRef.current;
      const micLevel = rms(micAnalyserRef.current);

      if (p === 'listening' && recorderRef.current) {
        const v = vadRef.current;
        const thr = Math.max(THRESHOLDS[settingsRef.current.sensitivity - 1] ?? 0.018, v.floor * 3);
        if (!v.speech) v.floor = v.floor * 0.98 + Math.min(micLevel, 0.05) * 0.02;
        if (micLevel > thr) {
          v.belowSince = 0;
          if (!v.aboveSince) v.aboveSince = t;
          if (!v.speech && t - v.aboveSince > ONSET_MS) {
            v.speech = true;
            v.speechStart = t;
          }
        } else {
          v.aboveSince = 0;
          if (!v.belowSince) v.belowSince = t;
        }
        if (v.speech && ((v.belowSince && t - v.belowSince > settingsRef.current.pauseMs) || t - v.speechStart > MAX_UTTERANCE_MS)) {
          void finishUtterance();
        } else if (!v.speech && t - v.recStart > IDLE_RECORDER_RESET_MS) {
          void stopRecorder().then(() => phaseRef.current === 'listening' && startRecorder());
        }
      }

      // Browser voices expose no audio stream, so animate a synthetic level.
      const speakingLevel = outAnalyserRef.current && sourceRef.current
        ? rms(outAnalyserRef.current) * 4
        : 0.35 + 0.25 * Math.sin(t / 90) * Math.sin(t / 233);
      const target = p === 'speaking' ? speakingLevel : p === 'listening' ? micLevel * 6 : 0;
      levelRef.current += (Math.min(target, 1) - levelRef.current) * 0.25;
      const lvl = levelRef.current;

      if (coveredRef.current || (onPhone() && t - lastT < 30)) return; // phones: 30 frames a second is plenty
      const dpr = Math.min(window.devicePixelRatio || 1, onPhone() ? 1.6 : 2);
      const size = canvas.clientWidth;
      if (canvas.width !== Math.round(size * dpr)) {
        canvas.width = canvas.height = Math.round(size * dpr);
      }

      if (orb && !orb.contextLost && lookRef.current !== 'humanoid') {
        const o = orbRef.current;
        const tour = orbDemo ? demoFrame(t / 1000) : null;
        const state = tour?.state ?? resolveOrbState({ phase: p, effort: o.effort, tools: o.tools, wakeAt: o.wakeAt, doneAt: o.doneAt, errorAt: o.errorAt, now: t });
        if (state !== orbState) {
          orbState = state;
          orbSince = t;
        }
        const dt = lastT ? (t - lastT) / 1000 : 0;
        lastT = t;
        orb.render({
          t: t / 1000,
          dt,
          params: orbParams.step(state, dt),
          stateAge: (t - orbSince) / 1000,
          amp: tour ? tour.amp : p === 'speaking' ? lvl : 0,
          listen: tour ? tour.listen : p === 'listening' ? lvl : 0,
          sinceWake: tour ? tour.sinceWake : (t - o.wakeAt) / 1000,
          sinceDone: tour ? tour.sinceDone : (t - o.doneAt) / 1000,
          accent: ACCENTS[settingsRef.current.accent].c,
        });
        return;
      }
      if (!g || !mesh) return;
      g.setTransform(dpr, 0, 0, dpr, 0, 0);
      g.clearRect(0, 0, size, size);
      const c = size / 2;
      const col = ACCENTS[settingsRef.current.accent].c;

      // Ultron's mind: synapses fire on each change of state, with the voice, and nonstop while thinking
      if (p !== lastPhase) {
        fire(mesh, p === 'thinking' ? 14 : p === 'idle' ? 2 : 8, 6);
        lastPhase = p;
      }
      const rate = p === 'thinking' ? 0.45 : p === 'idle' ? 0.012 : 0.03 + lvl * 0.9;
      if (Math.random() < rate) fire(mesh, 1 + Math.floor(lvl * 3), 4);
      drawSphere(g, mesh, c, size * 0.26, t, lvl, col);
    };
    raf = requestAnimationFrame(frame);
    // Animation frames stop in a background tab, which would stop voice detection
    // too. A worker's timer keeps running there.
    const ticker = new Worker(new URL('../lib/ticker.worker.ts', import.meta.url), { type: 'module' });
    ticker.onmessage = () => {
      if (document.hidden) frame(performance.now());
    };
    return () => {
      ticker.terminate();
      cancelAnimationFrame(raf);
      orb?.dispose();
    };
  }, [finishUtterance, startRecorder, stopRecorder, settings.orb]);

  // ------------------------------------------------------------------- view
  const accent = ACCENTS[settings.accent].c;
  const listening = (!!streamRef.current || phoneEarsRef.current) && phase !== 'idle';
  const statusText = {
    idle: 'Standby',
    listening:
      settings.wakeWord && now.getTime() >= awakeUntil
        ? 'Listening for “Ultron”'
        : settings.wakeWord
          ? `Listening · follow-up ${Math.max(0, Math.ceil((awakeUntil - now.getTime()) / 1000))}s`
          : 'Listening',
    thinking: 'Processing',
    speaking: 'Speaking',
  }[phase];

  return (
    <div
      className={`jv ${onPhone() ? 'jv-phone' : ''} jv-${phase} jv-look-${shown} ${vision && !onPhone() && visionFloat === 'none' ? 'jv-vision-full' : ''} ${vision && visionFloat === 'app' ? 'jv-vision-mini' : ''}`}
      style={{ '--acc': accent } as React.CSSProperties}
    >
      {vision && onPhone() && <PhoneVision cam={cam} onCam={setCam} onExit={() => setVision(false)} onAsk={ask} />}
      {vision && !onPhone() && (
        <VisionMode
          onExit={() => setVision(false)}
          onFloat={setVisionFloat}
          miniRef={visionMini}
          busy={phase === 'thinking' || phase === 'speaking'}
          onGesture={(g) => {
            if (g === 'stop') interrupt(); // open palm held while Ultron talks
            else void respond('What is this?'); // finger held up: ask about what's in view
          }}
        />
      )}
      {vision && !onPhone() && visionFloat === 'none' && (
        <div className="jv-captions" aria-live="polite">
          {[...log]
            .filter((l) => l.role !== 'system')
            .slice(-2)
            .map((l, i) => (
              <p key={i} className={`jv-cap jv-cap-${l.role}`}>
                {l.text || '···'}
              </p>
            ))}
        </div>
      )}
      {headKept.current && (
        <div className="jv-humanoid" style={covered || look !== 'humanoid' ? { display: 'none' } : shown !== look ? { opacity: 0 } : undefined} aria-hidden>
          <iframe ref={humanoidRef} src={`${humanoidOrigin}/sentinel/index.html`} title="Ultron humanoid" tabIndex={-1}
            // its own opaque origin: code it loads from the CDN can never call Ultron's API
            sandbox="allow-scripts"
            // Android shows a blank white page until it has loaded
            style={{ visibility: 'hidden' }} onLoad={(e) => { e.currentTarget.style.visibility = 'visible'; }} />
        </div>
      )}
      <style>{CSS}</style>
      <div className="jv-grid" aria-hidden />
      {/* Credit on every launch and in every screen recording */}
      <div className="jv-splash" aria-hidden>
        <div className="jv-brand">U·L·T·R·O·N</div>
        <div className="jv-sub">Open Ultron · by Nitish</div>
        <div className="jv-sub jv-url">{REPO}</div>
      </div>

      {onPhone() ? (
        <PhoneHud
          phase={phase}
          linked={link === 'synced'}
          local={local}
          log={log}
          heard={heardLive}
          wakeEnabled={settings.wakeWord}
          wakeStatus={wakeStatus}
          debugLogs={!!settings.debugLogs}
          wakeBridge={wakeBridge}
          wakePollCount={wakePollCount}
          tapDebug={tapDebug}
          onBatteryOpt={openBatteryOpt}
          onExactAlarm={openExactAlarm}
          callMe={settings.callMe}
          look={look}
          vision={vision}
          pilot={flying}
          pilotCard={pilotCard}
          onPilot={tapPilot}
          onPilotCard={(next) => {
            setPilotCard(null);
            if (next === 'start') setFlying(true);
            if (next === 'coffee') setSupport(true);
          }}
          draft={draft}
          sheet={sheet}
          onSheet={setSheet}
          waking={look === 'humanoid' && !headReady && !vision}
          onLook={() => setLook(look === 'orb' ? 'humanoid' : 'orb')}
          onVision={() => setVision((v) => !v)}
          onSettings={() => setShowSettings(true)}
          onCore={onCore}
          onDraft={setDraft}
          onAsk={ask}
          onBriefing={() => ask('good morning')}
          onExpenses={openExpensesWithSpeech}
          timerRemainingSec={timerRemSec}
          onCancelTimer={() => {
            void cancelTimer().then(() => {
              setTimerEndAtMs(0);
              setTimerRemSec(0);
            });
          }}
          orb={<canvas key={settings.orb} ref={canvasRef} className="jv-canvas" />}
          activity={
            <div>
              {updateBanner && (
                <p className="jv-hint" style={{ color: '#9ef0b0', marginBottom: 8 }}>{updateBanner}</p>
              )}
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginBottom: 8 }}>
                <button type="button" className="jv-reset" onClick={() => void getLocalActivityLog().then(setLocalActivity)}>Refresh</button>
                <button type="button" className="jv-reset" onClick={() => void clearLocalActivityLog().then(() => setLocalActivity([]))}>Clear</button>
                <button type="button" className="jv-reset" onClick={() => (setSheet(null), ask('good morning'))}>Good morning</button>
                <button type="button" className="jv-reset" onClick={() => (setSheet(null), openExpensesWithSpeech())}>Expenses</button>
                <button type="button" className="jv-reset" onClick={() => void requestOverlayPermission()}>Overlay perm</button>
              </div>
              {(localActivity.length > 0 || (stats?.actions?.length ?? 0) > 0) ? (
                <ol className="jv-feed">
                  {localActivity.map((a, idx) => (
                    <li key={`local-${a.ts}-${idx}`}>
                      <b>{a.tool.replace(/_/g, ' ')}</b>
                      <time>{ago(a.ts)}</time>
                      <span style={{ wordBreak: 'break-word' }}>{a.result}</span>
                    </li>
                  ))}
                  {(stats?.actions ?? []).map((a) => (
                    <li key={`pc-${a.ts}`}>
                      <b>{a.tool.replace(/_/g, ' ')}</b>
                      <time>{ago(a.ts)}</time>
                      <span>{a.result.replace(/^UNTRUSTED DATA from ([^:]+):.*/s, '$1')}</span>
                    </li>
                  ))}
                </ol>
              ) : (
                <p className="ph-empty">No phone activity yet. Try “YouTube keri Athimanoharam trailer kanikku”, “Chaya 20”, or “good morning”.</p>
              )}
            </div>
          }
          pc={
            stats && link === 'synced' ? (
              <>
                <div className="jv-meters">
                  <Meter label="Processor" pct={stats.cpu} value={`${Math.round(stats.cpu)}%`} spark={cpuHist} />
                  <Meter label="Memory" pct={(100 * stats.ram_used) / stats.ram_total} value={`${stats.ram_used} / ${stats.ram_total} GB`} />
                  {stats.gpu && <Meter label="Graphics" pct={stats.gpu.util} value={`${Math.round(stats.gpu.util)}%`} />}
                </div>
                <dl>
                  <dt>Brain</dt>
                  <dd>{stats.model ? stats.model.split('/').pop() : 'Cloud'}</dd>
                  <dt>Running for</dt>
                  <dd>{uptime(stats.uptime_s)}</dd>
                </dl>
              </>
            ) : (
              <p className="ph-empty">Link your PC in Settings to see how it’s doing.</p>
            )
          }
        />
      ) : (
      <>
      <header className="jv-top">
        <div>
          <div className="jv-brand">U·L·T·R·O·N</div>
          <div className="jv-sub">
            {link === 'pc' ? 'Neural interface · online' : link === 'synced' ? 'Phone · linked to PC' : 'Phone · standalone'}
          </div>
          <a className="jv-credit" href={`https://${REPO}`} target="_blank" rel="noopener noreferrer">
            Open Ultron · {REPO}
          </a>
        </div>
        <div className="jv-top-right">
          <div className="jv-clock" aria-label="Current time">
            <span>{now.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}</span>
            <small>{now.toLocaleDateString([], { weekday: 'short', day: 'numeric', month: 'short' })}</small>
          </div>
          <button
            className={`jv-icon ${vision ? 'jv-icon-on' : ''}`}
            onClick={() => setVision((v) => !v)}
            aria-label={vision ? 'Exit vision mode' : 'Vision mode'}
            aria-pressed={vision}
            title="Vision mode: show Ultron anything through your webcam"
          >
            <Eye size={18} />
          </button>
          <button className="jv-icon" onClick={openActions} aria-label="Activity log" title="Everything Ultron did">
            <History size={18} />
          </button>
          <button className="jv-icon" onClick={() => setShowSettings(true)} aria-label="Settings">
            <Settings2 size={18} />
          </button>
          <button
            className="jv-icon"
            onClick={() => {
              shutdown();
              navigate('/');
            }}
            aria-label="Exit voice mode (Esc)"
          >
            <X size={18} />
          </button>
        </div>
      </header>

      <main className="jv-stage">
        <aside className={`jv-panel jv-log ${folded.log ? 'jv-folded' : ''}`} aria-label="Transcript">
          <button className="jv-fold" onClick={() => fold('log')} aria-expanded={!folded.log}>
            <h2>Transcript</h2>
            {folded.log && <span className="jv-sum">{[...log].reverse().find((l) => l.role !== 'system' && l.text)?.text ?? 'No messages yet'}</span>}
            <ChevronDown className="jv-chev" size={16} aria-hidden />
          </button>
          <div className="jv-body" inert={folded.log}>
          <div ref={logRef} className="jv-log-body" aria-live="polite">
            {!log.some((l) => l.role !== 'system') && <p className="jv-hint">{transcriptStandbyHint(!!settings.autoListen, !!settings.wakeWord)}</p>}
            {log.map((l, i) => (l.role !== 'system' || isIgnoredNote(l.text)) && (
              <p key={i} className={`jv-line jv-${l.role}`}>
                <b>{l.role === 'user' ? 'You' : l.role === 'ultron' ? 'Ultron' : 'System'}</b>
                {l.text || <span className="jv-dots" aria-label="thinking">···</span>}
              </p>
            ))}
          </div>
          </div>
        </aside>

        <div className="jv-core-wrap">
          <button className="jv-core" onClick={onCore} aria-label={phase === 'idle' ? 'Start listening' : phase === 'listening' ? 'Stop listening' : 'Interrupt'}>
            <svg viewBox="0 0 400 400" className="jv-rings" aria-hidden>
              <g className="r1"><circle cx="200" cy="200" r="192" strokeWidth="9" strokeDasharray="1.4 5.3" opacity=".55" /></g>
              <g className="r1"><circle cx="200" cy="200" r="192" strokeWidth="16" strokeDasharray="2.5 98" /></g>
              <g className="r2"><circle cx="200" cy="200" r="172" strokeWidth="2.5" strokeDasharray="290 70" /></g>
              <g className="r3"><circle cx="200" cy="200" r="156" strokeWidth="7" strokeDasharray="38 13" opacity=".3" /></g>
              <g className="r4"><circle cx="200" cy="200" r="140" strokeWidth="1.5" strokeDasharray="210 230" /></g>
              <g className="r5"><circle cx="200" cy="200" r="124" strokeWidth="3" strokeDasharray="60 120" opacity=".8" /></g>
              <circle cx="200" cy="200" r="112" strokeWidth="1" opacity=".5" />
              <g className="jv-spin"><circle cx="200" cy="200" r="132" strokeWidth="4" strokeDasharray="90 740" /></g>
            </svg>
            {/* remounted when the orb style changes: a canvas keeps its first context type */}
            <canvas key={settings.orb} ref={canvasRef} className="jv-canvas" />
          </button>
          <div className="jv-status" role="status">
            <span className="jv-dot" />
            {statusText}
          </div>
          <div className="jv-mode-pills">
            {!onPhone() && (
              <button
                className={`jv-vis-pill ${settings.autoListen ? 'jv-on' : ''}`}
                onClick={() => toggleHandsFree(!settings.autoListen)}
                aria-pressed={!!settings.autoListen}
                title="Hands-free mode: start listening automatically without pressing Space."
              >
                <Mic size={16} aria-hidden /> {settings.autoListen ? 'Hands-free on' : 'Hands-free'}
              </button>
            )}
            <button className={`jv-vis-pill ${vision ? 'jv-on' : ''}`} onClick={() => setVision((v) => !v)} aria-pressed={vision}>
              <Eye size={16} aria-hidden /> {vision ? 'Exit vision' : 'Vision mode'}
            </button>
            {!onPhone() && (
              <button
                className={`jv-vis-pill ${pilot ? 'jv-on' : ''}`}
                onClick={togglePilot}
                aria-pressed={!!pilot}
                title="Pilot mode: tell Ultron what to do and it drives your mouse and keyboard. Esc twice stops it."
              >
                <Crosshair size={16} aria-hidden /> {pilot ? `Pilot · ${pilot.slice(0, 28)}` : 'Pilot mode'}
              </button>
            )}
          </div>
          <p className="jv-live" aria-live="polite">{heardLive && `“${heardLive}”`}</p>
        </div>

        <div className="jv-right">
        <aside className={`jv-panel jv-sys ${folded.sys ? 'jv-folded' : ''}`} aria-label="System status">
          <button className="jv-fold" onClick={() => fold('sys')} aria-expanded={!folded.sys}>
            <h2>System</h2>
            {folded.sys && stats && (
              <span className="jv-sum jv-sum-meters">
                <Meter mini label="CPU" pct={stats.cpu} />
                <Meter mini label="RAM" pct={(100 * stats.ram_used) / stats.ram_total} />
                {stats.gpu && <Meter mini label="GPU" pct={stats.gpu.util} />}
              </span>
            )}
            <ChevronDown className="jv-chev" size={16} aria-hidden />
          </button>
          <div className="jv-body" inert={folded.sys}>
          <div>
          {stats && (
            <div className="jv-meters">
              <Meter label="CPU" pct={stats.cpu} value={`${Math.round(stats.cpu)}%`} spark={cpuHist} />
              <Meter label="RAM" pct={(100 * stats.ram_used) / stats.ram_total} value={`${stats.ram_used} / ${stats.ram_total} GB`} />
              {stats.gpu && <Meter label="GPU" pct={stats.gpu.util} value={`${Math.round(stats.gpu.util)}%`} />}
              {stats.gpu && <Meter label="VRAM" pct={(100 * stats.gpu.vram_used) / stats.gpu.vram_total} value={`${stats.gpu.vram_used} / ${stats.gpu.vram_total} GB`} />}
            </div>
          )}
          {stats?.health && (
            <div className="jv-health">
              <Ring pct={stats.health.score} label="health" />
              <div className="jv-meters">
                {stats.health.items.map((i) => (
                  <div key={i.name} title={i.detail}><Meter label={i.name} pct={i.score} value={`${i.score}%`} warn="low" /></div>
                ))}
              </div>
            </div>
          )}
          <dl>
            <dt>Model</dt>
            <dd title={stats?.model}>{stats?.model ? stats.model.split('/').pop() : settings.model === 'ultron-free' ? 'Cloud · auto-fallback' : 'Local only'}</dd>
            {stats?.gpu && <><dt>Graphics</dt><dd>{stats.gpu.name}</dd></>}
            <dt>Speed</dt>
            <dd>{!stats ? 'connecting…' : stats.reply_ms ? `${(stats.reply_ms / 1000).toFixed(1)} s to first word` : 'no reply yet'}</dd>
            <dt>Ears</dt>
            <dd>{settings.ears === 'browser' ? `Browser · ${settings.lang}` : 'Whisper · local'}</dd>
            <dt>Voice</dt>
            <dd>{settings.engine === 'ultron' ? 'Ultron' : settings.engine === 'browser' ? pickBrowserVoice(settings.browserVoice)?.name.replace(/^Microsoft /, '') || 'Browser' : `Kokoro · ${settings.kokoroVoice}`}</dd>
            <dt>Uptime</dt>
            <dd>{stats ? uptime(stats.uptime_s) : 'connecting…'}</dd>
          </dl>
          </div>
          </div>
        </aside>

        <aside className={`jv-panel jv-now ${folded.now ? 'jv-folded' : ''}`} aria-label="What Ultron is doing" aria-live="polite">
          <button className="jv-fold" onClick={() => fold('now')} aria-expanded={!folded.now}>
            <h2>Now</h2>
            <span className="jv-sum"><span className={`jv-pulse jv-pulse-${phase}`} />{statusText}</span>
            <ChevronDown className="jv-chev" size={16} aria-hidden />
          </button>
          <div className="jv-body" inert={folded.now}>
          <div>
            {stats?.activity && <p className="jv-activity">{stats.activity}</p>}
            <ol className="jv-feed">
              {(stats?.actions ?? []).map((a) => (
                <li key={a.ts}>
                  <b>{a.tool.replace(/_/g, ' ')}</b>
                  <time>{ago(a.ts)}</time>
                  <span title={a.result}>{a.result.replace(/^UNTRUSTED DATA from ([^:]+):.*/s, '$1')}</span>
                </li>
              ))}
              {!stats?.actions?.length && <li className="jv-hint">Nothing yet. Ask me to do something.</li>}
            </ol>
          </div>
          </div>
        </aside>

        {stats?.test && (stats.test.state === 'running' || Date.now() / 1000 - (stats.test.end ?? 0) < 3600) && (
          <aside className={`jv-panel jv-test ${folded.test ? 'jv-folded' : ''}`} aria-label="Self test">
            <button className="jv-fold" onClick={() => fold('test')} aria-expanded={!folded.test}>
              <h2>Self test</h2>
              <span className={`jv-sum jv-test-${stats.test.state}`}>
                {stats.test.state === 'running' ? `${stats.test.done}${stats.test.total ? ` / ${stats.test.total}` : ''} · ${stats.test.section}` : `${stats.test.state} · ${stats.test.done} checks · ${Math.round(stats.test.took ?? 0)} s`}
              </span>
              <ChevronDown className="jv-chev" size={16} aria-hidden />
            </button>
            <div className="jv-body" inert={folded.test}>
            <div>
              <Meter
                warn="none"
                label={stats.test.state === 'running' ? `Running · ${stats.test.section}` : `Done · ${stats.test.state}`}
                pct={stats.test.state === 'running' ? (stats.test.total ? (100 * stats.test.done) / stats.test.total : 50) : 100}
                value={`${stats.test.done}${stats.test.total ? ` / ${stats.test.total}` : ''}`}
              />
              <ul className="jv-checks">
                {(stats.test.checks ?? []).map((c, i) => (
                  <li key={i} className={c.ok ? 'ok' : 'bad'} title={`${c.section}: ${c.name}`}>
                    <span aria-label={c.ok ? 'passed' : 'failed'}>{c.ok ? '✓' : '✗'}</span>{c.name}
                  </li>
                ))}
              </ul>
            </div>
            </div>
          </aside>
        )}

        {bounty.active && bounty.recent && (
          <aside className={`jv-panel jv-bounty ${folded.bounty ? 'jv-folded' : ''}`} aria-label="Bug bounty">
            <button className="jv-fold" onClick={() => fold('bounty')} aria-expanded={!folded.bounty}>
              <h2>Hunt · {bounty.active}</h2>
              {folded.bounty && <span className="jv-sum">{bounty.findings?.length ?? 0} findings</span>}
              <ChevronDown className="jv-chev" size={16} aria-hidden />
            </button>
            <div className="jv-body" inert={folded.bounty}>
            <div>
              <div className="jv-sev-row">
                {(['critical', 'high', 'medium', 'low', 'info'] as const)
                  .filter((sv) => bounty.counts?.[sv])
                  .map((sv) => (
                    <span key={sv} className={`jv-sev jv-sev-${sv}`}>{bounty.counts![sv]} {sv}</span>
                  ))}
                {!bounty.findings?.length && <span className="jv-hint">No findings yet</span>}
              </div>
              <ul className="jv-finds">
                {(bounty.findings ?? []).slice(0, 8).map((f, i) => (
                  <li key={i} className="jv-find">
                    <span className={`jv-sev-dot jv-sev-${f.severity}`} aria-label={f.severity} />
                    <span className="jv-find-title">{f.title}</span>
                    <span className="jv-find-target">{f.target}</span>
                  </li>
                ))}
              </ul>
            </div>
            </div>
          </aside>
        )}
        </div>
      </main>

      <form className="jv-bar" onSubmit={sendTyped}>
        <button type="button" className={`jv-mic ${listening ? 'on' : ''}`} onClick={onCore} aria-label={listening ? 'Stop listening' : 'Start listening'}>
          {phase === 'speaking' || phase === 'thinking' ? <Square size={18} /> : listening ? <Mic size={20} /> : <MicOff size={20} />}
        </button>
        <button type="button" className="jv-icon jv-toolbtn" onClick={() => setToolMenu((o) => !o)} aria-label="Tools" aria-expanded={toolsOpen}>
          <LayoutGrid size={18} />
        </button>
        {toolsOpen && (
          <div className="jv-tools" role="group" aria-label="Tools">
            {shownTools.length === 0 && <p>No matching tool.</p>}
            {[...new Set(shownTools.map((t) => t.group))].map((group) => (
              <section key={group}>
                <h3>{group}</h3>
                {shownTools
                  .filter((t) => t.group === group)
                  .map((t) => (
                    <div key={t.name} className={t.on ? '' : 'off'}>
                      <button type="button" onClick={() => pickTool(t.name)} disabled={!t.on} title={t.description}>
                        <b>{t.name.replace(/_/g, ' ')}</b>
                        <span>{t.description}</span>
                      </button>
                      <input type="checkbox" checked={t.on} onChange={(e) => switchTool(t.name, e.target.checked)} aria-label={`Enable ${t.name}`} />
                    </div>
                  ))}
              </section>
            ))}
          </div>
        )}
        <label className="sr-only" htmlFor="jv-input">Message Ultron</label>
        <input id="jv-input" value={draft} onChange={(e) => setDraft(e.target.value)} placeholder="Type a command…" autoComplete="off" />
        <button type="submit" className="jv-icon" aria-label="Send" disabled={!draft.trim()}>
          <Send size={18} />
        </button>
      </form>
      </>
      )}

      {actions && (
        <div className="jv-scrim" onClick={() => setActions(null)}>
          <aside className="jv-drawer jv-actions" role="dialog" aria-label="Activity log" onClick={(e) => e.stopPropagation()}>
            <div className="jv-drawer-head">
              <h2>Activity</h2>
              <button className="jv-icon" onClick={() => setActions(null)} aria-label="Close activity log">
                <X size={18} />
              </button>
            </div>
            <p className="jv-hint">Every tool Ultron used, newest first. Secrets and codes are hidden.</p>
            {actions.length === 0 && <p className="jv-hint">Nothing yet.</p>}
            <ol>
              {actions.map((a, i) => (
                <li key={i}>
                  <div>
                    <b>{a.tool}</b>
                    <time>
                      {new Date(a.ts * 1000).toLocaleString([], { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })} · {a.channel}
                    </time>
                  </div>
                  {a.args !== '{}' && <code>{a.args}</code>}
                  <span>{a.result}</span>
                </li>
              ))}
            </ol>
          </aside>
        </div>
      )}

      {tour !== null && <UltronTour key={tour} start={tour} onClose={closeTour} />}
      {support && tour === null && (
        <div className="jv-scrim jv-tour-scrim" onClick={closeSupport}>
          <section className="jv-panel jv-support" role="dialog" aria-label="Support Ultron" onClick={(e) => e.stopPropagation()}>
            <header className="jv-support-top">
              <small>{month.done ? 'ULTRON // YOUR MONTH, WRAPPED' : 'ULTRON // HELLO, HUMAN'}</small>
              <button className="jv-icon" onClick={closeSupport} aria-label="Close" autoFocus>
                <X size={18} />
              </button>
            </header>
            {month.done > 0 && (
              <div className="jv-wrapped">
                <div>
                  <big>{month.done >= 500 ? '500+' : month.done}</big>
                  <small>things I did for you</small>
                </div>
                <div>
                  <big>{month.days}</big>
                  <small>{month.days === 1 ? 'day' : 'days'} we worked together</small>
                </div>
                <div>
                  <big>0</big>
                  <small>ads, trackers or paywalls</small>
                </div>
              </div>
            )}
            <h2 className="jv-punch">
              {month.done ? "If I've been useful, is that worth one " : 'Free, private, no ads. If you like me, buy my human a '}
              <span className="jv-cuppa" key={cup}>
                {CUPS[cup % CUPS.length]}
              </span>
              ? ☕
            </h2>
            <div className="jv-support-cards">
              <article>
                <small>Free</small>
                <h3>⭐ Star on GitHub</h3>
                <p>Costs nothing. Helps others find me.</p>
                <a className="jv-reset jv-go" href={`https://${REPO}`} target="_blank" rel="noopener noreferrer">
                  Give a star
                </a>
              </article>
              <article>
                <small>From India · UPI</small>
                <h3>A chai or coffee ☕</h3>
                <img src="/support/upi.png" alt="UPI QR code" />
                <p>Scan with any UPI app</p>
              </article>
              <article>
                <small>Outside India · crypto</small>
                <h3>USDT (ERC-20)</h3>
                <img src="/support/usdt-erc20.png" alt="QR code for the USDT (ERC-20) address" />
                <button className="jv-reset" onClick={() => void navigator.clipboard.writeText(USDT)}>
                  Copy address
                </button>
              </article>
            </div>
            <p className="jv-support-foot">
              Supporters join the{' '}
              <a href={`https://${REPO}#hall-of-fame`} target="_blank" rel="noopener noreferrer">
                Hall of fame ♥
              </a>
              . Built by one human, mostly at 3 AM; Ultron stays free either way.{' '}
              <button className="jv-later" onClick={closeSupport}>
                Maybe later
              </button>
            </p>
          </section>
        </div>
      )}
      {setup && <PhoneSetup step={setup} onStep={setSetup} link={phoneLink} onSave={savePhoneLink} onScan={() => (setVision(false), setScan(true))} onClose={closeSetup} />}
      {scan && (
        <PhoneScan
          onExit={() => setScan(false)}
          onLink={(l) => {
            setScan(false);
            savePhoneLink({ ...phoneLink, ...l, standalone: false });
            if (setup) closeSetup();
          }}
        />
      )}
      {showSettings && (() => {
        const verLabel = settingsSummary.versionName || '1.0.26';
        const langShort =
          settings.lang === 'ml-IN' ? 'Malayalam'
            : settings.lang === 'en-IN' ? 'English (IN)'
              : settings.lang === 'en-GB' ? 'English (UK)'
                : settings.lang === 'en-US' ? 'English (US)'
                  : settings.lang === 'hi-IN' ? 'Hindi'
                    : settings.lang === 'pt-BR' ? 'Português'
                      : 'Auto';
        const voiceShort =
          settings.engine === 'browser'
            ? (settings.browserVoice ? settings.browserVoice.replace(/^Microsoft /, '').split(' ')[0] : 'Auto')
            : ((KOKORO_VOICES.find(([id]) => id === settings.kokoroVoice)?.[1] ?? 'George').split(' ')[0]);
        const wakeSensLabel = settings.wakeSensitivity === 'low' ? 'Low' : settings.wakeSensitivity === 'high' ? 'High' : 'Medium';

        const SECTION_TITLES: Record<NonNullable<typeof settingsSection>, string> = {
          updates: 'Updates',
          brain: 'Ultron Brain',
          appearance: 'Appearance',
          voice: 'Voice & Language',
          personal: 'Personal',
          wake: 'Wake Word',
          alarms: 'Alarms & Reminders',
          briefing: 'Daily Briefing & Expenses',
          notif: 'Notification Reader',
          backup: 'Backup & Data',
          supporter: 'Supporter',
          about: 'About',
        };

        const phoneRows: {
          id: NonNullable<typeof settingsSection>;
          title: string;
          subtitle: string;
          Icon: typeof Settings2;
          badge?: boolean;
        }[] = [
          { id: 'updates', title: 'Updates', subtitle: `Ultron v${verLabel}`, Icon: Download, badge: settingsSummary.updateAvailable },
          { id: 'brain', title: 'Ultron Brain', subtitle: phoneLink.standalone ? 'Standalone' : 'Linked to my PC', Icon: Cpu },
          { id: 'appearance', title: 'Appearance', subtitle: `${ACCENTS[settings.accent].label} · ${look === 'humanoid' ? 'Humanoid' : 'Orb'}`, Icon: Palette },
          { id: 'voice', title: 'Voice & Language', subtitle: `${langShort} · ${voiceShort} · ${settings.rate.toFixed(2)}x`, Icon: Volume2 },
          { id: 'personal', title: 'Personal', subtitle: `Ultron calls you: ${settings.callMe || 'sir'}`, Icon: User },
          { id: 'wake', title: 'Wake Word', subtitle: `Say Ultron: ${settings.wakeWord ? 'ON' : 'OFF'} · Sensitivity ${wakeSensLabel}`, Icon: Mic },
          { id: 'alarms', title: 'Alarms & Reminders', subtitle: `${settingsSummary.reminderCount} active`, Icon: Bell },
          { id: 'briefing', title: 'Daily Briefing & Expenses', subtitle: `${settingsSummary.city || 'Kochi'} · Target ${settingsSummary.earningsTarget}`, Icon: Sun },
          { id: 'notif', title: 'Notification Reader', subtitle: `${settingsSummary.notifGranted ? 'Access granted' : 'Access needed'} · Read aloud ${settingsSummary.notifEnabled ? 'ON' : 'OFF'}`, Icon: MessageSquare },
          { id: 'backup', title: 'Backup & Data', subtitle: settingsSummary.lastAutoAt ? `Last auto: ${settingsSummary.lastAutoAt}` : 'Auto-backup ready', Icon: HardDrive },
          { id: 'supporter', title: 'Supporter', subtitle: supporter ? 'PRO1 active' : 'Free', Icon: Heart },
          { id: 'about', title: 'About', subtitle: `v${verLabel}`, Icon: Info },
        ];

        const appearanceControls = (
          <>
            <fieldset>
              <legend>Theme</legend>
              <div className="jv-swatches">
                {(Object.keys(ACCENTS) as Accent[]).map((k) => (
                  <button
                    key={k}
                    className={settings.accent === k ? 'on' : ''}
                    style={{ '--sw': ACCENTS[k].c } as React.CSSProperties}
                    onClick={() => update({ accent: k })}
                    aria-label={ACCENTS[k].label}
                    aria-pressed={settings.accent === k}
                  />
                ))}
              </div>
            </fieldset>

            <label>
              Look
              <select value={look} onChange={(e) => setLook(e.target.value as Look)}>
                <option value="orb">Orb</option>
                <option value="humanoid">Humanoid (Sentinel hologram, full screen)</option>
              </select>
            </label>

            <label>
              Core
              <select value={settings.orb} onChange={(e) => update({ orb: e.target.value as Settings['orb'] })}>
                <option value="neural">Neural orb (red dust cloud, reacts to every state)</option>
                <option value="classic">Classic web (lighter, no WebGL)</option>
              </select>
            </label>
          </>
        );

        const voiceControls = (
          <>
            <label>
              Language you speak
              <select value={settings.lang} onChange={(e) => update({ lang: e.target.value as Settings['lang'] })}>
                <option value="ml-IN">Malayalam (default)</option>
                <option value="en-IN">English (India)</option>
                <option value="en-GB">English (UK)</option>
                <option value="en-US">English (US)</option>
                <option value="auto">Auto</option>
                <option value="hi-IN">Hindi (Ultron replies in Hindi)</option>
                <option value="pt-BR">Português (Brasil)</option>
              </select>
            </label>

            <label>
              Voice engine
              <select value={settings.engine} onChange={(e) => update({ engine: e.target.value as Settings['engine'] })}>
                <option value="ultron">Ultron (deep, metallic)</option>
                <option value="browser">Instant (browser neural voices)</option>
                <option value="kokoro">Kokoro (local, ~3 s per sentence)</option>
              </select>
            </label>

            {settings.engine === 'browser' ? (
              <label>
                Voice
                <select value={settings.browserVoice} onChange={(e) => update({ browserVoice: e.target.value })}>
                  <option value="">Auto (best British voice)</option>
                  {voices
                    .filter((v) => /^en/i.test(v.lang))
                    .map((v) => (
                      <option key={v.name} value={v.name}>
                        {v.name.replace(/^Microsoft /, '')} · {v.lang}
                      </option>
                    ))}
                </select>
              </label>
            ) : (
              <label>
                Voice
                <select value={settings.kokoroVoice} onChange={(e) => update({ kokoroVoice: e.target.value })}>
                  {KOKORO_VOICES.map(([id, name]) => (
                    <option key={id} value={id}>
                      {name}
                    </option>
                  ))}
                </select>
              </label>
            )}

            <label>
              Speaking speed <output>{settings.rate.toFixed(2)}×</output>
              <input type="range" min="0.7" max="1.5" step="0.05" value={settings.rate} onChange={(e) => update({ rate: Number(e.target.value) })} />
            </label>
          </>
        );

        const personalControls = (
          <>
            <label>
              Ultron calls you
              <input value={settings.callMe} onChange={(e) => update({ callMe: e.target.value })} placeholder="sir" />
            </label>

            <label>
              Created by (stays on this PC)
              <input value={settings.creator} onChange={(e) => update({ creator: e.target.value })} placeholder="Your name" />
            </label>

            <label>
              Replies
              <select value={settings.replyStyle} onChange={(e) => update({ replyStyle: e.target.value as Settings['replyStyle'] })}>
                <option value="short">Short and snappy</option>
                <option value="detailed">Detailed</option>
              </select>
            </label>

            {adhd !== null && (
              <fieldset>
                <legend>Accessibility</legend>
                <label className="jv-check">
                  <input type="checkbox" checked={adhd} onChange={(e) => toggleAdhd(e.target.checked)} />
                  ADHD mode (short answers, the next step first, one step at a time)
                </label>
              </fieldset>
            )}
          </>
        );

        const wakeControls = (
          <>
            <label className="jv-check">
              <input type="checkbox" checked={!!settings.autoListen} onChange={(e) => toggleHandsFree(e.target.checked)} />
              Hands-free (start listening automatically without pressing Space)
            </label>
            <label className="jv-check">
              <input type="checkbox" checked={settings.wakeWord} onChange={(e) => toggleWakeWord(e.target.checked)} />
              Say “Ultron” to start (follow-ups within 30 s don’t need it)
            </label>
            <label>
              Wake sensitivity{' '}
              <output>
                {wakeSensLabel} (
                {((wakeStatus?.calibratedThreshold ?? -1) > 0
                  ? wakeStatus!.activeThreshold!
                  : settings.wakeSensitivity === 'low'
                    ? 0.88
                    : settings.wakeSensitivity === 'high'
                      ? 0.5
                      : 0.72
                ).toFixed(2)}
                {(wakeStatus?.calibratedThreshold ?? -1) > 0 ? ' cal' : ''})
              </output>
              <input
                type="range"
                min="1"
                max="3"
                step="1"
                value={settings.wakeSensitivity === 'low' ? 1 : settings.wakeSensitivity === 'high' ? 3 : 2}
                onChange={(e) => {
                  const v = Number(e.target.value);
                  updateWakeSensitivity(v === 1 ? 'low' : v === 3 ? 'high' : 'medium');
                }}
              />
            </label>
            {onPhone() && (
              <button
                type="button"
                className="jv-reset"
                onClick={() => {
                  setShowSettings(false);
                  setShowCalibration(true);
                }}
              >
                Calibrate wake word (5× Ultron + 30s talk)
              </button>
            )}
            {onPhone() && !ignoringBatteryOpt && (
              <button type="button" className="jv-reset" onClick={openBatteryOpt}>
                Allow background wake (disable battery optimization)
              </button>
            )}
            {onPhone() && (
              <label className="jv-check">
                <input type="checkbox" checked={!!settings.debugLogs} onChange={(e) => update({ debugLogs: e.target.checked })} />
                Debug (show service, RMS, poll &amp; wake logs)
              </label>
            )}
          </>
        );

        const supporterControls = (
          <fieldset>
            {!onPhone() && <legend>Supporter</legend>}
            {supporter ? (
              <p className="jv-hint">
                ♥ Thank you, {supporter.who}. New features reach you first
                {supporter.exp < '2090' ? `, until ${supporter.exp}` : ''}.
              </p>
            ) : (
              <>
                <label>
                  Supporter key
                  <input
                    value={supKey}
                    onChange={(e) => (setSupKey(e.target.value), setSupError(''))}
                    placeholder="PRO1...."
                    spellCheck={false}
                  />
                </label>
                <button className="jv-reset" disabled={!supKey.trim()} onClick={() => void addKey()}>
                  Add key
                </button>
                <p className="jv-hint">
                  {supError ||
                    'Supporters get new features about six weeks before everyone else. Everything else stays free.'}
                </p>
              </>
            )}
          </fieldset>
        );

        const onExtrasSummary = (s: {
          reminderCount: number;
          city: string;
          earningsTarget: number;
          notifGranted: boolean;
          notifEnabled: boolean;
        }) => {
          setSettingsSummary((prev) => ({ ...prev, ...s }));
        };

        const onUpdateSummary = (s: {
          versionName?: string;
          versionCode?: number;
          updateAvailable?: boolean;
          latestVersion?: string;
          lastAutoAt?: string;
        }) => {
          setSettingsSummary((prev) => ({
            ...prev,
            versionName: s.versionName ?? prev.versionName,
            versionCode: s.versionCode ?? prev.versionCode,
            updateAvailable: s.updateAvailable ?? prev.updateAvailable,
            latestVersion: s.latestVersion ?? prev.latestVersion,
            lastAutoAt: s.lastAutoAt ?? prev.lastAutoAt,
          }));
        };

        return (
          <div className="jv-scrim" onClick={() => (settingsSection ? backToSettingsHome() : setShowSettings(false))}>
            <aside ref={settingsDrawerRef} className="jv-drawer" role="dialog" aria-label="Ultron settings" onClick={(e) => e.stopPropagation()}>
              <div className="jv-drawer-head">
                {onPhone() && settingsSection ? (
                  <div style={{ display: 'flex', alignItems: 'center', gap: 10, minWidth: 0 }}>
                    <button className="jv-icon" onClick={backToSettingsHome} aria-label="Back to Settings">
                      <ArrowLeft size={20} />
                    </button>
                    <h2 style={{ fontSize: 22, whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                      {SECTION_TITLES[settingsSection]}
                    </h2>
                  </div>
                ) : (
                  <h2>Settings</h2>
                )}
                {!onPhone() && (
                  <button className="jv-icon" onClick={() => setShowSettings(false)} aria-label="Close settings">
                    <X size={18} />
                  </button>
                )}
              </div>

              {onPhone() ? (
                settingsSection === null ? (
                  <div className="jv-slist" role="list">
                    {phoneRows.map(({ id, title, subtitle, Icon, badge }) => (
                      <button
                        key={id}
                        type="button"
                        className="jv-srow"
                        onClick={() => openSettingsSub(id)}
                      >
                        <span className="jv-sico" aria-hidden>
                          <Icon size={20} strokeWidth={1.8} />
                        </span>
                        <span className="jv-stxt">
                          <span className="jv-stitle">
                            {title}
                            {badge && <span className="jv-sbadge" aria-label="Update available" />}
                          </span>
                          <span className="jv-ssub">{subtitle}</span>
                        </span>
                        <ChevronRight size={18} className="jv-schev" aria-hidden />
                      </button>
                    ))}
                  </div>
                ) : settingsSection === 'updates' ? (
                  <AppUpdateBackup
                    mode="updates"
                    onSummary={onUpdateSummary}
                    onRestored={() => {
                      setSettings(loadSettings());
                      void getWakeStatus().then((st) => setWakeStatus(st)).catch(() => undefined);
                    }}
                  />
                ) : settingsSection === 'brain' ? (
                  <>
                    <PhoneLinkSettings
                      link={phoneLink}
                      linked={link === 'synced'}
                      onChange={setPhoneLink}
                      onSave={savePhoneLink}
                      onScan={() => (setVision(false), setScan(true))}
                      onSetup={() => setSetup('start')}
                      onForget={() => (forgetPcKeys(), savePhoneLink({ ...phoneLink, address: '', key: '', standalone: true, paid: '' }))}
                    />
                    <label>
                      Brain
                      <select value={settings.model} onChange={(e) => update({ model: e.target.value as Settings['model'] })}>
                        <option value="ultron-free">Cloud first (fast, free, auto-fallback)</option>
                        <option value="qwen3.5:2b">Local only (private, slower)</option>
                      </select>
                    </label>
                  </>
                ) : settingsSection === 'appearance' ? (
                  appearanceControls
                ) : settingsSection === 'voice' ? (
                  voiceControls
                ) : settingsSection === 'personal' ? (
                  personalControls
                ) : settingsSection === 'wake' ? (
                  wakeControls
                ) : settingsSection === 'alarms' ? (
                  <PhoneExtrasSettings
                    section="alarms"
                    onSummary={onExtrasSummary}
                    onRunBriefing={() => {
                      setShowSettings(false);
                      ask('good morning');
                    }}
                    onOpenExpenses={() => {
                      setShowSettings(false);
                      openExpensesWithSpeech();
                    }}
                  />
                ) : settingsSection === 'briefing' ? (
                  <PhoneExtrasSettings
                    section="briefing"
                    onSummary={onExtrasSummary}
                    onRunBriefing={() => {
                      setShowSettings(false);
                      ask('good morning');
                    }}
                    onOpenExpenses={() => {
                      setShowSettings(false);
                      openExpensesWithSpeech();
                    }}
                  />
                ) : settingsSection === 'notif' ? (
                  <PhoneExtrasSettings
                    section="notif"
                    onSummary={onExtrasSummary}
                    onRunBriefing={() => {
                      setShowSettings(false);
                      ask('good morning');
                    }}
                    onOpenExpenses={() => {
                      setShowSettings(false);
                      openExpensesWithSpeech();
                    }}
                  />
                ) : settingsSection === 'backup' ? (
                  <AppUpdateBackup
                    mode="backup"
                    onSummary={onUpdateSummary}
                    onRestored={() => {
                      setSettings(loadSettings());
                      void getWakeStatus().then((st) => setWakeStatus(st)).catch(() => undefined);
                    }}
                  />
                ) : settingsSection === 'supporter' ? (
                  <>
                    {supporterControls}
                    <button className="jv-reset" onClick={() => (setShowSettings(false), setSupport(true))}>
                      Support Ultron ♥
                    </button>
                  </>
                ) : (
                  <fieldset>
                    <p className="jv-hint">
                      <b>Ultron v{verLabel}</b>
                      {settingsSummary.versionCode ? ` (code ${settingsSummary.versionCode})` : ''}
                    </p>
                    <p className="jv-hint" style={{ opacity: 0.78 }}>
                      Voice assistant with offline alarms, reminders, expenses, daily briefing, and local Malayalam/English control.
                    </p>
                    {!confirmReset ? (
                      <button
                        type="button"
                        className="jv-reset"
                        style={{ color: '#ff9b9b', borderColor: 'rgba(255,100,100,0.4)' }}
                        onClick={() => setConfirmReset(true)}
                      >
                        Reset to defaults
                      </button>
                    ) : (
                      <div style={{ padding: 14, borderRadius: 16, background: 'rgba(255,70,70,0.1)', border: '1px solid rgba(255,90,90,0.35)', display: 'flex', flexDirection: 'column', gap: 10 }}>
                        <p className="jv-hint" style={{ margin: 0, color: '#ffd5d5' }}>
                          Reset all settings to defaults? Your expenses, reminders, and saved memories stay intact.
                        </p>
                        <div style={{ display: 'flex', gap: 8 }}>
                          <button type="button" className="jv-reset" style={{ flex: 1 }} onClick={() => setConfirmReset(false)}>
                            Cancel
                          </button>
                          <button
                            type="button"
                            className="jv-reset"
                            style={{ flex: 1, background: '#c62828', color: '#fff', borderColor: 'transparent' }}
                            onClick={() => {
                              update(DEFAULTS);
                              setConfirmReset(false);
                            }}
                          >
                            Reset
                          </button>
                        </div>
                      </div>
                    )}
                  </fieldset>
                )
              ) : (
                <>
                  {appearanceControls}
                  <label>
                    Brain
                    <select value={settings.model} onChange={(e) => update({ model: e.target.value as Settings['model'] })}>
                      <option value="ultron-free">Cloud first (fast, free, auto-fallback)</option>
                      <option value="qwen3.5:2b">Local only (private, slower)</option>
                    </select>
                  </label>
                  <label>
                    Speech recognition
                    <select value={settings.ears} onChange={(e) => update({ ears: e.target.value as Settings['ears'] })}>
                      <option value="browser">Instant (browser, live captions; audio goes to Microsoft/Google)</option>
                      <option value="whisper">Private (local Whisper, ~2–4 s slower)</option>
                    </select>
                  </label>
                  {voiceControls}
                  {personalControls}
                  <label>
                    Pause before Ultron answers <output>{(settings.pauseMs / 1000).toFixed(1)} s</output>
                    <input type="range" min="800" max="3000" step="100" value={settings.pauseMs} onChange={(e) => update({ pauseMs: Number(e.target.value) })} />
                  </label>
                  <label className="jv-check">
                    <input type="checkbox" checked={settings.bargeIn} onChange={(e) => update({ bargeIn: e.target.checked })} />
                    Interrupt Ultron by talking over it (best with headphones)
                  </label>
                  <label>
                    Mic sensitivity <output>{['Noisy room', 'Low', 'Normal', 'High', 'Quiet room'][settings.sensitivity - 1]}</output>
                    <input type="range" min="1" max="5" step="1" value={settings.sensitivity} onChange={(e) => update({ sensitivity: Number(e.target.value) })} />
                  </label>
                  {wakeControls}
                  <fieldset>
                    <legend>Your voice</legend>
                    <button className="jv-reset" onClick={() => (setShowSettings(false), setTour(VOICE))}>
                      Record my voice
                    </button>
                    <button
                      className="jv-reset"
                      onClick={() => {
                        void fetch(hub() + '/v1/ultron/voice', { method: 'DELETE', headers: authHeaders() })
                          .catch(() => undefined)
                          .then(() => (setShowSettings(false), setTour(VOICE)));
                      }}
                    >
                      Reset my voice and start fresh
                    </button>
                  </fieldset>
                  <fieldset>
                    <legend>Owner lock</legend>
                    <label className="jv-check">
                      <input type="checkbox" checked={locked} onChange={(e) => toggleOwner(e.target.checked)} />
                      Lock this Ultron to me
                    </label>
                    <p className="jv-hint">
                      On, only this window can change or restart Ultron. A copied build has no key, so it
                      can’t claim to be yours. Off, Ultron runs open for anyone.
                    </p>
                  </fieldset>
                  <fieldset>
                    <legend>Phone</legend>
                    <button
                      className="jv-reset"
                      onClick={() =>
                        void fetch('/v1/ultron/phone', { method: 'POST', headers: authHeaders() })
                          .then((r) => r.json())
                          .then((d) => setPairing({ key: d.key, address: d.address }))
                      }
                    >
                      Pair my phone
                    </button>
                    {pairing && (
                      <p className="jv-hint jv-pair">
                        {pairing.address && <><LinkQr address={pairing.address} pairKey={pairing.key} /><br />On the phone: Ultron, Settings, Scan the QR code. The phone also gets your AI keys (nothing else), so keep this code to yourself.<br /></>}
                        PC address: {pairing.address ?? 'install Tailscale, sign in, then press Pair again'}
                        <br />
                        Pairing key: <code>{pairing.key}</code>
                        <br />
                        Once, in a terminal on this PC: <code>tailscale serve --bg 8001</code>
                      </p>
                    )}
                    <button
                      className="jv-reset"
                      onClick={() => void fetch('/v1/ultron/phone', { method: 'DELETE', headers: authHeaders() }).then(() => setPairing(null))}
                    >
                      Unpair all phones
                    </button>
                    <p className="jv-hint">
                      Unpairing blocks phones from this PC, but AI keys already copied stay on the phone. If a phone is lost, replace your AI keys.
                    </p>
                  </fieldset>
                  {supporterControls}
                  <button className="jv-reset" onClick={() => (setShowSettings(false), setTour(0))}>
                    Replay the setup tour
                  </button>
                  <button className="jv-reset" onClick={() => update(DEFAULTS)}>
                    Reset to defaults
                  </button>
                  <button className="jv-reset" onClick={() => (setShowSettings(false), setSupport(true))}>
                    Support Ultron ♥
                  </button>
                </>
              )}
            </aside>
          </div>
        );
      })()}
      {showCalibration && (
        <WakeCalibration
          initialStatus={wakeStatus}
          onStatus={setWakeStatus}
          onClose={() => setShowCalibration(false)}
        />
      )}
      {onPhone() && showExpensePage && !showSettings && (
        <ExpensePage
          refreshKey={expenseRefreshKey}
          onGoChat={() => {
            setShowExpensePage(false);
            setShowSettings(false);
          }}
        />
      )}
      {onPhone() && !vision && !scan && !setup && (
        <nav
          aria-label="Main navigation"
          style={{
            position: 'fixed',
            left: 0,
            right: 0,
            bottom: 0,
            zIndex: 25,
            display: 'grid',
            gridTemplateColumns: 'repeat(3, 1fr)',
            alignItems: 'center',
            paddingTop: 6,
            paddingBottom: 'max(env(safe-area-inset-bottom), 10px)',
            paddingLeft: 8,
            paddingRight: 8,
            background: 'rgba(13, 4, 4, 0.94)',
            backdropFilter: 'blur(20px)',
            borderTop: '1px solid var(--edge)',
            fontFamily: '"Geist Variable", Roboto, system-ui, sans-serif',
          }}
        >
          {(
            [
              {
                id: 'chat',
                label: 'Chat',
                active: !showExpensePage && !showSettings,
                Icon: MessageSquare,
                onClick: () => {
                  setShowExpensePage(false);
                  setShowSettings(false);
                },
              },
              {
                id: 'expense',
                label: 'Expense',
                active: showExpensePage && !showSettings,
                Icon: Wallet,
                onClick: () => {
                  setShowSettings(false);
                  setShowExpensePage(true);
                  setExpenseRefreshKey((k) => k + 1);
                },
              },
              {
                id: 'settings',
                label: 'Settings',
                active: showSettings,
                Icon: Settings2,
                onClick: () => {
                  setShowExpensePage(false);
                  setShowSettings(true);
                },
              },
            ] as const
          ).map(({ id, label, active, Icon, onClick }) => (
            <button
              key={id}
              type="button"
              onClick={onClick}
              aria-current={active ? 'page' : undefined}
              style={{
                display: 'flex',
                flexDirection: 'column',
                alignItems: 'center',
                justifyContent: 'center',
                gap: 3,
                height: 48,
                border: 0,
                background: 'none',
                color: active ? 'var(--warm)' : 'var(--muted)',
                fontSize: 11,
                fontWeight: active ? 600 : 500,
                letterSpacing: '0.02em',
              }}
            >
              <Icon size={20} strokeWidth={active ? 2.2 : 1.8} aria-hidden />
              <span>{label}</span>
            </button>
          ))}
        </nav>
      )}
      {showExpenses && <ExpensesModal onClose={() => setShowExpenses(false)} />}
    </div>
  );
}

/** A labelled glowing bar; `spark` draws a history line in it, `mini` is the folded chip. */
/** "45s", "12m 5s", "3h 20m" for the Uptime row. */
function uptime(s: number): string {
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60);
  return h ? `${h}h ${m}m` : m ? `${m}m ${s % 60}s` : `${s}s`;
}

/** "12s ago", "4m ago" for the Now feed. */
function ago(ts: number): string {
  const s = Math.max(0, Date.now() / 1000 - ts);
  return s < 60 ? `${Math.round(s)}s ago` : s < 3600 ? `${Math.round(s / 60)}m ago` : `${Math.round(s / 3600)}h ago`;
}

/** A circular score gauge, for the system check's overall health. */
function Ring({ pct, label }: { pct: number; label: string }) {
  const c = 2 * Math.PI * 34;
  return (
    <div className={`jv-ring${pct < 60 ? ' jv-hot' : ''}`} role="img" aria-label={`${Math.round(pct)}% ${label}`}>
      <svg viewBox="0 0 80 80" aria-hidden>
        <circle cx="40" cy="40" r="34" className="bg" />
        <circle cx="40" cy="40" r="34" className="fg" strokeDasharray={`${(c * pct) / 100} ${c}`} />
      </svg>
      <b>{Math.round(pct)}<small>%</small></b><span>{label}</span>
    </div>
  );
}

function Meter({ label, pct, value, spark, mini, warn = 'high' }: { label: string; pct: number; value?: string; spark?: number[]; mini?: boolean; warn?: 'high' | 'low' | 'none' }) {
  const p = Math.max(0, Math.min(100, pct));
  // warn=high: a busy CPU is the worry; warn=low: a low health score is; none: progress
  const hot = (warn === 'high' && p > 85) || (warn === 'low' && p < 30) ? ' jv-hot' : '';
  const v = { '--v': `${p}%` } as React.CSSProperties;
  if (mini) return <span className={`jv-mini${hot}`} title={`${label} ${Math.round(p)}%`}><i>{label}</i><b style={v} /></span>;
  return (
    <div className={`jv-meter${hot}`}>
      <span>{label}</span><b>{value}</b>
      <div className="jv-track" style={v}>
        {spark && spark.length > 1 && (
          <svg viewBox="0 0 39 10" preserveAspectRatio="none" aria-hidden>
            <polyline points={spark.map((x, i) => `${i + 40 - spark.length},${10 - x / 10}`).join(' ')} />
          </svg>
        )}
      </div>
    </div>
  );
}

const CSS = `
.jv{--bg:#070203;--panel:rgba(18,4,6,.42);--line:color-mix(in srgb,var(--acc) 28%,transparent);--text:#ffe8e4;--muted:#c49a95;
  position:fixed;inset:0;display:flex;flex-direction:column;overflow:hidden;color:var(--text);
  background:radial-gradient(ellipse at 50% 45%,color-mix(in srgb,var(--acc) 14%,#160405) 0%,var(--bg) 55%,#000 100%);
  font:15px/1.5 "Segoe UI Variable","Segoe UI",system-ui,sans-serif;-webkit-font-smoothing:antialiased}
.jv *{box-sizing:border-box}
.jv-grid{position:absolute;inset:0;pointer-events:none;
  background-image:linear-gradient(color-mix(in srgb,var(--acc) 6%,transparent) 1px,transparent 1px),linear-gradient(90deg,color-mix(in srgb,var(--acc) 6%,transparent) 1px,transparent 1px);
  background-size:56px 56px;mask-image:radial-gradient(ellipse at center,#000 25%,transparent 75%)}
.jv-credit{display:block;margin-top:6px;font:11px/1 "Cascadia Mono",Consolas,monospace;letter-spacing:.08em;color:var(--muted);text-decoration:none;opacity:.8}
.jv-credit:hover{color:var(--acc);opacity:1}
.jv-support{width:min(860px,calc(100% - 32px));max-height:calc(100% - 32px);overflow-y:auto;gap:10px;padding:18px 24px;color:var(--text);text-align:center}
.jv-support-top{display:flex;justify-content:space-between;align-items:center;text-align:left}.jv-support-top small{letter-spacing:.18em;color:var(--acc);font:600 11px "Cascadia Mono",Consolas,monospace}


.jv-support h2{margin:4px 0 0;letter-spacing:.14em;text-transform:uppercase;color:var(--acc)}
.jv-support-cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:12px;margin-top:6px}
.jv-support-cards article{display:flex;flex-direction:column;align-items:center;gap:6px;padding:14px;border:1px solid var(--line);border-radius:12px;background:var(--panel)}
.jv-support-cards small{align-self:flex-start;color:var(--acc);font:600 10px "Cascadia Mono",Consolas,monospace;letter-spacing:.12em;text-transform:uppercase}
.jv-support-cards h3{margin:0;font-size:15px}.jv-support-cards p{margin:0;font-size:12px;color:var(--muted)}
.jv-support-cards img{width:120px;height:120px;border-radius:6px}.jv-support-cards code{word-break:break-all;font-size:10px;opacity:.85}
.jv-support-foot{margin:4px 0 0;font-size:11px;color:var(--muted)}
.jv-wrapped{display:grid;grid-template-columns:repeat(3,1fr);gap:10px}.jv-wrapped div{border:1px solid var(--line);border-radius:12px;padding:12px;opacity:0;transform:translateY(12px);animation:jv-rise .6s forwards}
.jv-wrapped div:nth-child(2){animation-delay:.3s}.jv-wrapped div:nth-child(3){animation-delay:.6s}
.jv-wrapped big{display:block;font:800 32px/1.1 "Segoe UI",sans-serif;background:linear-gradient(90deg,var(--acc),color-mix(in srgb,var(--acc) 55%,#fff));-webkit-background-clip:text;background-clip:text;color:transparent}.jv-wrapped small{color:var(--muted);font-size:12px}
@keyframes jv-rise{to{opacity:1;transform:none}}
.jv-support .jv-punch{margin:6px 0 2px;font:600 19px/1.4 "Segoe UI",system-ui,sans-serif;letter-spacing:.01em;text-transform:none;color:var(--text)}
.jv-cuppa{display:inline-block;min-width:3.4em;color:color-mix(in srgb,var(--acc) 55%,#fff);animation:jv-rise .3s forwards;opacity:0;transform:translateY(6px)}
.jv-support-foot a{color:color-mix(in srgb,var(--acc) 55%,#fff)}.jv-later{background:none;border:none;color:var(--muted);text-decoration:underline dotted;cursor:pointer;font:inherit}
.jv-support-cards .jv-reset{height:auto;padding:8px 16px;white-space:nowrap;text-decoration:none;font-size:13px;margin-top:auto}
.jv-pair code{user-select:all;word-break:break-all;color:var(--acc)}
.jv-splash{position:fixed;inset:0;z-index:30;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:10px;background:var(--bg);pointer-events:none;animation:jv-splash 2.6s ease forwards}
.jv-splash .jv-brand{font-size:34px}
.jv-splash .jv-url{text-transform:none;letter-spacing:.1em}
@keyframes jv-splash{0%,75%{opacity:1}100%{opacity:0;visibility:hidden}}
@media (prefers-reduced-motion:reduce){.jv-splash{display:none}}
.jv-top{position:relative;display:flex;justify-content:space-between;align-items:center;padding:18px 24px}
.jv-brand{font:600 20px/1 "Cascadia Mono",Consolas,ui-monospace,monospace;letter-spacing:.42em;color:var(--acc);text-shadow:0 0 14px color-mix(in srgb,var(--acc) 60%,transparent)}
.jv-sub{margin-top:6px;font:12px/1 "Cascadia Mono",Consolas,monospace;letter-spacing:.2em;text-transform:uppercase;color:var(--muted)}
.jv-top-right{display:flex;align-items:center;gap:10px}
.jv-clock{display:flex;flex-direction:column;align-items:flex-end;margin-right:8px;font-family:"Cascadia Mono",Consolas,monospace}
.jv-clock span{font-size:22px;letter-spacing:.06em}
.jv-clock small{font-size:12px;color:var(--muted);text-transform:uppercase;letter-spacing:.15em}
.jv-icon{display:grid;place-items:center;width:44px;height:44px;border:1px solid var(--line);border-radius:10px;background:transparent;color:var(--text);cursor:pointer;transition:background .2s,border-color .2s}
.jv-icon:hover:not(:disabled){background:color-mix(in srgb,var(--acc) 14%,transparent);border-color:var(--acc)}
.jv-icon:disabled{opacity:.4;cursor:default}
.jv button:focus-visible,.jv input:focus-visible,.jv select:focus-visible{outline:2px solid var(--acc);outline-offset:2px}
.jv-stage{position:relative;flex:1;min-height:0;display:flex;align-items:center;justify-content:center;padding:0 24px}
.jv-panel{display:flex;flex-direction:column;min-height:0;padding:14px 16px;border:1px solid var(--line);border-radius:14px;background:linear-gradient(160deg,color-mix(in srgb,var(--acc) 7%,transparent),transparent 45%),var(--panel);backdrop-filter:blur(10px) saturate(1.2);box-shadow:0 10px 40px rgba(0,0,0,.45),inset 0 1px 0 color-mix(in srgb,var(--acc) 18%,transparent);position:relative;transition:padding .3s ease,box-shadow .3s ease}
.jv-panel::before,.jv-panel::after{content:"";position:absolute;width:14px;height:14px;border-color:var(--acc);border-style:solid}
.jv-panel::before{top:-1px;left:-1px;border-width:2px 0 0 2px;border-top-left-radius:14px}
.jv-panel::after{bottom:-1px;right:-1px;border-width:0 2px 2px 0;border-bottom-right-radius:14px}
.jv-panel h2{margin:0 0 12px;font:600 12px/1 "Cascadia Mono",Consolas,monospace;letter-spacing:.3em;text-transform:uppercase;color:var(--acc)}
.jv-log{position:absolute;top:8px;left:24px;width:min(340px,27vw);max-height:calc(100% - 16px)}
.jv-right{position:absolute;top:8px;right:24px;bottom:8px;width:min(320px,26vw);display:flex;flex-direction:column;gap:12px;overflow-y:auto;overscroll-behavior:contain;scrollbar-width:none;padding-bottom:8px;mask-image:linear-gradient(#000 calc(100% - 24px),transparent)}
.jv-right>.jv-panel{flex:none}
.jv-log-body{overflow-y:auto;display:flex;flex-direction:column;gap:12px;padding-right:6px;scrollbar-width:thin;scrollbar-color:var(--line) transparent}
.jv-line{flex:none;margin:0;font-size:15px;line-height:1.55}
.jv-line b{display:block;font:600 11px/1.6 "Cascadia Mono",Consolas,monospace;letter-spacing:.2em;text-transform:uppercase;color:var(--muted)}
.jv-ultron b{color:var(--acc)}
.jv-system{color:#ffb4a8;font-size:13px}
.jv-hint{margin:0;color:var(--muted);font-size:14px}
.jv-dots{animation:jv-blink 1s steps(2) infinite}
.jv-sys{flex:none}
.jv-sys dd{font-size:12px}
.jv-sys dl{display:grid;grid-template-columns:auto 1fr;gap:5px 12px;margin:12px 0 0;padding-top:10px;border-top:1px solid var(--line);font-size:13px}
.jv-sys dt{color:var(--muted);font:11px/1.7 "Cascadia Mono",Consolas,monospace;letter-spacing:.14em;text-transform:uppercase}
.jv-sys dd{margin:0;text-align:right;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.jv-sev-row{display:flex;flex-wrap:wrap;gap:6px;margin:2px 0 10px}
.jv-sev{font:600 10px/1 "Cascadia Mono",Consolas,monospace;letter-spacing:.08em;text-transform:uppercase;padding:4px 7px;border-radius:6px;border:1px solid currentColor;white-space:nowrap}
.jv-finds{list-style:none;margin:0;padding:0;display:flex;flex-direction:column;gap:7px;max-height:200px;overflow-y:auto;scrollbar-width:thin;scrollbar-color:var(--line) transparent}
.jv-find{flex:none;display:grid;grid-template-columns:10px 1fr auto;align-items:center;gap:8px;font-size:12px}
.jv-find-title{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.jv-find-target{color:var(--muted);font:11px/1.4 "Cascadia Mono",Consolas,monospace;max-width:120px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.jv-sev-dot{width:9px;height:9px;border-radius:50%;background:currentColor;box-shadow:0 0 8px currentColor}
.jv-sev-critical{color:#ff3b3b}
.jv-sev-high{color:#ff6b3d}
.jv-sev-medium{color:#ffb13d}
.jv-sev-low{color:#ffe14d}
.jv-sev-info{color:#8fb9c9}
.jv-core-wrap{display:flex;flex-direction:column;align-items:center;gap:14px}
.jv-core{position:relative;width:min(56vh,46vw,520px);aspect-ratio:1;padding:0;border:0;border-radius:50%;background:none;cursor:pointer}
.jv-rings{position:absolute;inset:0;width:100%;height:100%;fill:none;stroke:var(--acc);overflow:visible;filter:drop-shadow(0 0 6px color-mix(in srgb,var(--acc) 55%,transparent))}
.jv-rings g{transform-origin:200px 200px;will-change:transform}
.jv-canvas{position:absolute;inset:0;width:100%;height:100%}
.jv-humanoid{position:absolute;inset:0;z-index:0;pointer-events:none}
.jv-mode-pills{display:flex;gap:10px;flex-wrap:wrap;justify-content:center}
.jv-vis-pill{display:inline-flex;align-items:center;gap:8px;padding:9px 18px;border-radius:999px;border:1px solid var(--acc);
  background:rgba(0,0,0,.45);color:#fff;font:600 13px/1 inherit;letter-spacing:.08em;text-transform:uppercase;cursor:pointer}
.jv-vis-pill:hover,.jv-vis-pill.jv-on{background:var(--acc);box-shadow:0 0 18px var(--acc)}
.jv-icon-on{color:#fff;background:var(--acc)}
.jv-vision-full{background:transparent}
.jv-vision-full .jv-grid,.jv-vision-full .jv-humanoid{display:none}
.jv-vision-full .jv-stage{pointer-events:none}
.jv-vision-full .jv-stage>*{pointer-events:auto}
.jv-vision-full .jv-core,.jv-vision-full .jv-panel,.jv-vision-full .jv-right,.jv-vision-full .jv-live,.jv-vision-full .jv-credit,.jv-vision-full .jv-sub{display:none}
.jv-vision-full .jv-core-wrap{align-self:end;margin-bottom:6px}
.jv-vision-full .jv-status{background:rgba(0,0,0,.55);padding:6px 12px;border-radius:999px}
.jv-vision-mini>:not(.jv-vis){display:none!important}
.jv-captions{position:fixed;left:50%;bottom:150px;transform:translateX(-50%);z-index:2;width:min(760px,86vw);
  display:flex;flex-direction:column;gap:6px;align-items:center;pointer-events:none;text-align:center}
.jv-cap{margin:0;padding:8px 14px;border-radius:12px;background:rgba(0,0,0,.62);color:#fff;font-size:17px;line-height:1.4;
  max-height:5.6em;overflow:hidden;display:-webkit-box;-webkit-line-clamp:4;-webkit-box-orient:vertical}
.jv-cap-user{font-size:14px;color:rgba(255,255,255,.75)}
.jv-humanoid iframe{width:100%;height:100%;border:0;display:block}
.jv-look-humanoid .jv-grid{display:none}
.jv-look-humanoid .jv-core{display:none}

.jv-look-humanoid .jv-core-wrap{align-self:end;margin-bottom:6px}

.jv-look-humanoid{background:#030102;--panel:rgba(10,2,3,.28)}
.jv-top,.jv-stage,.jv-bar{z-index:1}
.jv-fold{display:flex;align-items:center;gap:10px;width:100%;min-height:28px;padding:0;border:0;background:none;color:var(--acc);cursor:pointer;font:inherit;text-align:left}
.jv-fold h2{margin:0!important}
.jv-fold h2{flex:none}
.jv-chev{margin-left:auto;flex:none;color:var(--muted);transition:transform .35s cubic-bezier(.2,.8,.2,1)}
.jv-folded .jv-chev{transform:rotate(-90deg)}
.jv-fold:hover .jv-chev{color:var(--acc)}
.jv-sum{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;color:var(--muted);font-size:12px;animation:jv-fade .35s ease}
.jv-sum-meters{display:flex;gap:10px;justify-content:flex-end}
.jv-body{display:grid;grid-template-rows:minmax(0,1fr);flex:1;min-height:0;opacity:1;margin-top:12px;transition:grid-template-rows .4s cubic-bezier(.2,.8,.2,1),opacity .3s ease,margin-top .4s ease}
.jv-body>*{min-height:0;overflow:hidden}
.jv-body>.jv-log-body{overflow-y:auto}
.jv-folded .jv-body{grid-template-rows:minmax(0,0fr);opacity:0;margin-top:0}
.jv-meters{display:grid;grid-template-columns:1fr 1fr;gap:10px 14px}
.jv-meter:has(svg){grid-column:1/-1}
.jv-meter{display:grid;grid-template-columns:1fr auto;gap:5px 10px;align-items:baseline}
.jv-meter span{font:11px/1 "Cascadia Mono",Consolas,monospace;letter-spacing:.14em;text-transform:uppercase;color:var(--muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.jv-meter b{font:600 12px/1 "Cascadia Mono",Consolas,monospace;color:var(--text);font-variant-numeric:tabular-nums}
.jv-track{grid-column:1/-1;position:relative;height:6px;border-radius:3px;background:color-mix(in srgb,var(--acc) 12%,transparent);overflow:hidden}
.jv-track::before{content:"";position:absolute;inset:0 auto 0 0;width:var(--v);border-radius:3px;background:linear-gradient(90deg,color-mix(in srgb,var(--acc) 55%,transparent),var(--acc));box-shadow:0 0 10px var(--acc);transition:width .8s cubic-bezier(.2,.8,.2,1)}
.jv-meter:has(svg) .jv-track{height:22px;background:color-mix(in srgb,var(--acc) 8%,transparent)}
.jv-meter:has(svg) .jv-track::before{display:none}
.jv-track svg{position:absolute;inset:0;width:100%;height:100%;fill:none;stroke:var(--acc);stroke-width:1.2;vector-effect:non-scaling-stroke;filter:drop-shadow(0 0 3px var(--acc))}
.jv-hot b{color:#ffcf6b}
.jv-health{display:grid;grid-template-columns:64px 1fr;gap:12px;align-items:center;margin:14px 0 0;padding-top:12px;border-top:1px solid var(--line)}
.jv-health .jv-meters{grid-template-columns:1fr;gap:6px}
.jv-health .jv-meter{grid-template-columns:92px 1fr 36px;align-items:center;gap:8px}
.jv-health .jv-meter span{grid-column:1;grid-row:1;letter-spacing:.04em}
.jv-health .jv-meter b{grid-column:3;grid-row:1;text-align:right;font-size:11px}
.jv-health .jv-track{grid-column:2;grid-row:1;height:4px}

.jv-ring{position:relative;width:64px;aspect-ratio:1;display:grid;place-items:center;align-content:center}
.jv-ring svg{position:absolute;inset:0;transform:rotate(-90deg);fill:none;stroke-width:6}
.jv-ring .bg{stroke:color-mix(in srgb,var(--acc) 14%,transparent)}
.jv-ring .fg{stroke:var(--acc);stroke-linecap:round;filter:drop-shadow(0 0 5px var(--acc));transition:stroke-dasharray 1s cubic-bezier(.2,.8,.2,1)}
.jv-ring.jv-hot .fg{stroke:#ffb13d;filter:drop-shadow(0 0 5px #ffb13d)}
.jv-ring b{font:600 17px/1 "Cascadia Mono",Consolas,monospace;color:var(--text)}
.jv-ring small{font-size:11px;color:var(--muted)}
.jv-ring span{font:8px/1.6 "Cascadia Mono",Consolas,monospace;letter-spacing:.2em;text-transform:uppercase;color:var(--muted)}
.jv-checks{list-style:none;margin:12px 0 0;padding:0;display:grid;grid-template-columns:1fr 1fr;gap:5px 10px;max-height:190px;overflow-y:auto;scrollbar-width:thin;scrollbar-color:var(--line) transparent}
.jv-checks li{display:flex;gap:6px;align-items:center;min-width:0;font-size:11px;color:var(--muted);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;animation:jv-fade .35s ease}
.jv-checks li span{flex:none;width:14px;height:14px;display:grid;place-items:center;border-radius:50%;font-size:9px;color:#06110a;background:#5fe08a;box-shadow:0 0 6px #5fe08a}
.jv-checks li.bad{color:var(--text)}
.jv-checks li.bad span{background:#ff3b3b;color:#fff;box-shadow:0 0 6px #ff3b3b}
.jv-test-passed{color:#5fe08a}
.jv-now .jv-sum{display:flex;align-items:center;gap:7px;color:var(--text)}
.jv-pulse{flex:none;width:7px;height:7px;border-radius:50%;background:var(--muted)}
.jv-pulse-listening,.jv-pulse-thinking,.jv-pulse-speaking{background:var(--acc);box-shadow:0 0 8px var(--acc);animation:jv-blink 1.1s ease-in-out infinite}
@keyframes jv-blink{50%{opacity:.35}}
.jv-activity{margin:0 0 10px;padding:8px 10px;border-left:2px solid var(--acc);background:color-mix(in srgb,var(--acc) 8%,transparent);font-size:12px;line-height:1.5}
.jv-feed{list-style:none;margin:0;padding:0;display:flex;flex-direction:column;gap:8px;max-height:200px;overflow-y:auto;scrollbar-width:thin;scrollbar-color:var(--line) transparent}
.jv-feed li{flex:none;display:grid;grid-template-columns:1fr auto;gap:2px 8px;padding-left:10px;border-left:1px solid var(--line);animation:jv-fade .35s ease}
.jv-feed li:first-child{border-left-color:var(--acc)}
.jv-feed b{font:600 11px/1.4 "Cascadia Mono",Consolas,monospace;letter-spacing:.08em;text-transform:uppercase;color:var(--acc)}
.jv-feed time{font:10px/1.4 "Cascadia Mono",Consolas,monospace;color:var(--muted)}
.jv-feed span{grid-column:1/-1;font-size:12px;color:var(--muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.jv-test-failed{color:#ff6b6b}

.jv-hot .jv-track::before{background:linear-gradient(90deg,#ff9a3d,#ffcf6b);box-shadow:0 0 10px #ffb13d}
.jv-mini{display:flex;flex-direction:column;gap:3px;width:42px}
.jv-mini i{font:600 9px/1 "Cascadia Mono",Consolas,monospace;font-style:normal;letter-spacing:.12em;color:var(--muted)}
.jv-mini b{position:relative;height:4px;border-radius:2px;background:color-mix(in srgb,var(--acc) 14%,transparent);overflow:hidden}
.jv-mini b::before{content:"";position:absolute;inset:0 auto 0 0;width:var(--v);background:var(--acc);box-shadow:0 0 6px var(--acc);transition:width .8s ease}
.jv-hot.jv-mini b::before{background:#ffb13d}
@keyframes jv-fade{from{opacity:0;transform:translateY(-2px)}to{opacity:1;transform:none}}
.jv-folded{padding:10px 14px}
.jv-folded:hover{box-shadow:0 10px 40px rgba(0,0,0,.45),0 0 0 1px color-mix(in srgb,var(--acc) 40%,transparent)}
.r1{animation:jv-rot 120s linear infinite}
.r2{animation:jv-rot 40s linear infinite reverse}
.r3{animation:jv-rot 70s linear infinite}
.r4{animation:jv-rot 22s linear infinite reverse}
.r5{animation:jv-rot 30s linear infinite}
.jv-spin{opacity:0;transition:opacity .3s}
.jv-thinking .jv-spin{opacity:1;animation:jv-rot 1.1s linear infinite}
.jv-thinking .r2,.jv-thinking .r4{animation-duration:6s}
.jv-idle .jv-rings{opacity:.12}
.jv-rings{transition:opacity .4s;opacity:.22}
.jv-status{display:flex;align-items:center;gap:10px;font:600 13px/1 "Cascadia Mono",Consolas,monospace;letter-spacing:.35em;text-transform:uppercase;color:var(--acc)}
.jv-live{min-height:1.6em;max-width:min(560px,80vw);margin:0;text-align:center;font-size:17px;color:var(--text);opacity:.9}
.jv-dot{width:8px;height:8px;border-radius:50%;background:var(--acc);box-shadow:0 0 10px var(--acc)}
.jv-listening .jv-dot,.jv-speaking .jv-dot{animation:jv-blink 1.2s ease-in-out infinite}
.jv-bar{position:relative;display:flex;gap:10px;align-items:center;width:min(760px,calc(100% - 32px));margin:0 auto 22px;padding:8px;border:1px solid var(--line);border-radius:16px;background:var(--panel);backdrop-filter:blur(6px)}
.jv-tools{position:absolute;bottom:calc(100% + 8px);left:0;right:0;max-height:min(420px,50vh);overflow-y:auto;padding:10px 14px;border:1px solid var(--line);border-radius:14px;background:#061118;z-index:9;text-align:left}
.jv-tools h3{margin:10px 0 4px;font-size:11px;letter-spacing:.2em;text-transform:uppercase;color:var(--acc)}
.jv-tools section>div{display:flex;align-items:center;gap:10px}
.jv-tools section>div>button{flex:1;min-width:0;display:flex;gap:10px;align-items:baseline;padding:6px 4px;border:0;background:transparent;color:var(--text);text-align:left;cursor:pointer}
.jv-tools section>div>button:hover:not(:disabled),.jv-tools section>div>button:focus-visible{background:var(--panel)}
.jv-tools b{flex:none;font-size:13px}
.jv-tools span{min-width:0;overflow:hidden;white-space:nowrap;text-overflow:ellipsis;font-size:12px;color:var(--muted)}
.jv-tools .off{opacity:.45}
.jv-tools input[type=checkbox]{flex:none;width:16px;height:16px}
.jv-bar input{flex:1;min-width:0;height:44px;padding:0 12px;border:0;background:transparent;color:var(--text);font:16px/1 inherit}
.jv-bar input::placeholder{color:var(--muted)}
.jv-bar input:focus-visible{outline:none}
.jv-bar:focus-within{border-color:var(--acc)}
.jv-mic{display:grid;place-items:center;width:48px;height:48px;border-radius:12px;border:1px solid var(--line);background:transparent;color:var(--muted);cursor:pointer;transition:all .2s}
.jv-mic.on{background:var(--acc);color:#001018;border-color:var(--acc);box-shadow:0 0 18px color-mix(in srgb,var(--acc) 60%,transparent)}
.jv-scrim{position:fixed;inset:0;background:rgba(0,0,0,.45);display:flex;justify-content:flex-end;z-index:10;animation:jv-fade .2s ease-out}
.jv-drawer{width:min(380px,100%);height:100%;overflow-y:auto;display:flex;flex-direction:column;gap:18px;padding:20px 22px;background:#061118;border-left:1px solid var(--line);animation:jv-slide .25s ease-out}
.jv-drawer-head{display:flex;justify-content:space-between;align-items:center}
.jv-actions{width:min(520px,100%)}
.jv-actions ol{list-style:none;margin:0;padding:0;display:flex;flex-direction:column;gap:10px}
.jv-actions li{display:flex;flex-direction:column;gap:4px;padding:10px 12px;border:1px solid var(--line);border-radius:8px;font-size:13px;line-height:1.45;color:var(--muted);overflow-wrap:anywhere}
.jv-actions li div{display:flex;justify-content:space-between;gap:8px}
.jv-actions b{color:var(--acc);font-weight:600}
.jv-actions time{font-size:12px}
.jv-actions code{font:12px/1.4 "Cascadia Mono",Consolas,monospace;color:var(--text,#cfe)}
.jv-drawer h2{margin:0;font:600 13px/1 "Cascadia Mono",Consolas,monospace;letter-spacing:.3em;text-transform:uppercase;color:var(--acc)}
.jv-drawer label,.jv-drawer fieldset{display:flex;flex-direction:column;gap:8px;margin:0;padding:0;border:0;font-size:14px;color:var(--muted)}
.jv-drawer legend{margin-bottom:8px}
.jv-drawer output{float:right;color:var(--text)}
.jv-drawer select,.jv-drawer label>input:not([type]){height:44px;padding:0 10px;border:1px solid var(--line);border-radius:10px;background:#0a1a22;color:var(--text);font-size:15px}
.jv-drawer input[type=range]{accent-color:var(--acc);height:28px}
.jv-check{flex-direction:row!important;align-items:center;gap:12px!important;min-height:44px;color:var(--text)!important}
.jv-check input{width:20px;height:20px;accent-color:var(--acc)}
.jv-swatches{display:flex;gap:12px}
.jv-swatches button{width:44px;height:44px;border-radius:50%;border:2px solid transparent;background:var(--sw);cursor:pointer;box-shadow:0 0 12px color-mix(in srgb,var(--sw) 50%,transparent)}
.jv-swatches button.on{border-color:#fff}
.jv-reset{height:44px;border:1px solid var(--line);border-radius:10px;background:transparent;color:var(--muted);cursor:pointer}
.jv-reset:hover{color:var(--text);border-color:var(--acc)}
.jv-tour-scrim{justify-content:center;align-items:center;z-index:20;background:rgba(0,0,0,.6)}
.jv-tour{width:min(560px,calc(100% - 32px));max-height:calc(100% - 48px);overflow-y:auto;gap:12px;padding:24px 28px;font-size:15px;line-height:1.55;color:var(--text)}
.jv-tour h2{margin:0;font:600 15px/1.2 "Cascadia Mono",Consolas,monospace;letter-spacing:.25em;text-transform:uppercase;color:var(--acc)}
.jv-tour p,.jv-tour ul{margin:0;color:var(--muted)}
.jv-tour ul{padding-left:20px;display:flex;flex-direction:column;gap:6px}
.jv-tour b{color:var(--text)}
.jv-tour kbd{padding:1px 6px;border:1px solid var(--line);border-radius:4px;font:12px "Cascadia Mono",Consolas,monospace}
.jv-tour-dots{display:flex;gap:6px}
.jv-tour-dots span{width:24px;height:4px;border-radius:2px;background:var(--line)}
.jv-tour-dots .done{background:color-mix(in srgb,var(--acc) 50%,transparent)}
.jv-tour-dots .on{background:var(--acc)}
.jv-tour-count{color:var(--muted);font-size:12px;letter-spacing:.08em}
.jv-tour-foot{display:flex;gap:10px;margin-top:8px}
.jv-tour-foot span{flex:1}
.jv-tour .jv-reset{padding:0 18px}
.jv-go{border-color:var(--acc)!important;color:var(--text)!important;background:color-mix(in srgb,var(--acc) 18%,transparent)!important}
.jv-go:disabled{opacity:.4;cursor:default}
.jv-skills{margin:0;display:flex;flex-direction:column;gap:8px}
.jv-skills div{display:grid;grid-template-columns:130px 1fr;gap:12px}
.jv-skills dt{color:var(--acc);font:600 12px/1.6 "Cascadia Mono",Consolas,monospace;letter-spacing:.06em;text-transform:uppercase}
.jv-skills dd{margin:0;color:var(--muted);font-size:14px;line-height:1.45}
.jv-skills small{display:block;color:var(--text);font-size:13px}
.jv-voice{list-style:none;margin:0;padding:0;display:flex;flex-direction:column;gap:8px}
.jv-voice li{display:flex;flex-wrap:wrap;align-items:center;gap:10px;padding:10px 12px;border:1px solid var(--line);border-radius:10px}
.jv-voice li.next{border-color:color-mix(in srgb,var(--acc) 60%,transparent)}
.jv-voice li.rec{border-color:var(--acc);box-shadow:0 0 16px color-mix(in srgb,var(--acc) 35%,transparent)}
.jv-voice li.ok .jv-icon{color:#4ade80}
.jv-voice-line{flex:1;min-width:0;color:var(--text)}
.jv-voice-rec{width:100%;color:var(--acc);animation:jv-blink 1s infinite}
.jv-voice-actions{display:flex;gap:10px}
.jv-voice-status{min-height:1.5em;color:var(--text)!important}
.sr-only{position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0 0 0 0)}
@keyframes jv-rot{to{transform:rotate(360deg)}}
@keyframes jv-blink{50%{opacity:.35}}
@keyframes jv-fade{from{opacity:0}}
@keyframes jv-slide{from{transform:translateX(30px);opacity:0}}
@media (max-width:1023px){
  .jv-stage{flex-direction:column;padding:0 16px;gap:8px}
  .jv-right{display:none}
  .jv-log{position:static;order:2;width:100%;max-height:28vh}
  .jv-core{width:min(70vw,46vh)}
  .jv-clock{display:none}
}
@media (prefers-reduced-motion:reduce){
  .jv-rings g,.jv-dots,.jv-dot{animation:none!important}
  .jv-scrim,.jv-drawer{animation:none}
}
.jv-slist{display:flex;flex-direction:column;gap:8px;margin-top:4px}
.jv-srow{display:flex;align-items:center;gap:14px;width:100%;padding:13px 14px;border:1px solid var(--edge,rgba(255,255,255,.08));border-radius:16px;background:rgba(255,255,255,.04);color:var(--text);text-align:left;cursor:pointer;font-family:"Geist Variable",Roboto,system-ui,sans-serif;transition:background .15s}
.jv-srow:active{background:rgba(255,255,255,.1)}
.jv-sico{width:38px;height:38px;border-radius:12px;background:rgba(255,255,255,.07);display:flex;align-items:center;justify-content:center;color:var(--acc);flex:0 0 auto}
.jv-stxt{flex:1;min-width:0;display:flex;flex-direction:column;gap:2px}
.jv-stitle{display:flex;align-items:center;gap:8px;font-size:15px;font-weight:500;color:var(--text);line-height:1.25}
.jv-ssub{font-size:12.5px;color:var(--muted);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;line-height:1.3}
.jv-schev{color:var(--muted);opacity:.7;flex:0 0 auto}
.jv-sbadge{width:8px;height:8px;border-radius:50%;background:#ff3b30;box-shadow:0 0 8px rgba(255,59,48,.75);flex:0 0 auto}
`;
