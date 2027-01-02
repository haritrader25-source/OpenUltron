import { useCallback, useEffect, useMemo, useRef, useState, type TouchEvent } from 'react';
import { ChevronLeft, ChevronRight, RefreshCw, Trash2, X } from 'lucide-react';
import {
  addDebt,
  deleteDebt,
  deleteExpense,
  getAccountBalance,
  getBriefingConfig,
  listDebts,
  listExpenses,
  setAccountBalance,
  settleDebt,
  updateDebt,
  updateExpense,
  type AccountBalanceState,
  type DebtDirection,
  type DebtItem,
  type DebtSummary,
  type ExpenseItem,
} from '../lib/phone';

export type ExpenseViewTab = 'daily' | 'weekly' | 'monthly';

type Props = {
  refreshKey?: number;
  onGoChat: () => void;
};

const LOCAL_TZ = 'Asia/Kolkata';
const SHORT_MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
const FULL_MONTHS = [
  'January', 'February', 'March', 'April', 'May', 'June',
  'July', 'August', 'September', 'October', 'November', 'December',
];
const WEEKDAYS = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];

function pad2(n: number): string {
  return String(n).padStart(2, '0');
}

function fmtDateStr(d: Date): string {
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function parseDateStr(s: string): Date {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(s);
  if (!m) return new Date();
  return new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]), 12, 0, 0, 0);
}

function addDays(dateStr: string, delta: number): string {
  const d = parseDateStr(dateStr);
  d.setDate(d.getDate() + delta);
  return fmtDateStr(d);
}

function addMonths(monthStr: string, delta: number): string {
  const [y, m] = monthStr.split('-').map(Number);
  const d = new Date(y, m - 1 + delta, 1, 12, 0, 0, 0);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}`;
}

/** Returns actual calendar today (YYYY-MM-DD) in Asia/Kolkata — never cached at app start. */
function kolkataTodayStr(): string {
  try {
    const parts = new Intl.DateTimeFormat('en-CA', {
      timeZone: LOCAL_TZ,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
    }).formatToParts(new Date());
    const y = parts.find((p) => p.type === 'year')?.value;
    const m = parts.find((p) => p.type === 'month')?.value;
    const d = parts.find((p) => p.type === 'day')?.value;
    if (y && m && d) return `${y}-${m}-${d}`;
  } catch {
    // fallback to device local calendar date
  }
  return fmtDateStr(new Date());
}

/** Returns Monday (YYYY-MM-DD) of the week containing dateStr. Week always starts Monday. */
function mondayOf(dateStr: string): string {
  const d = parseDateStr(dateStr);
  const dow = d.getDay(); // Sun=0, Mon=1, ..., Sat=6
  const diff = dow === 0 ? -6 : 1 - dow;
  d.setDate(d.getDate() + diff);
  return fmtDateStr(d);
}

function daysInMonth(monthStr: string): number {
  const [y, m] = monthStr.split('-').map(Number);
  return new Date(y, m, 0).getDate();
}

function fmtAmount(n: number): string {
  const r = Math.round(n * 100) / 100;
  return Number.isInteger(r) ? r.toLocaleString('en-IN') : r.toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
}

function fmtAmountPlain(n: number): string {
  const r = Math.round(n * 100) / 100;
  return Number.isInteger(r) ? String(r) : r.toFixed(2).replace(/\.?0+$/, '');
}

function fmtWholeRupee(n: number): string {
  return Math.round(n).toLocaleString('en-IN');
}

function fmtBarCompact(n: number): string {
  const r = Math.round(n);
  return r >= 1000 ? `${(r / 1000).toFixed(r % 1000 === 0 ? 0 : 1)}k` : String(r);
}

function fmtQty(q: number): string {
  const r = Math.round(q * 100) / 100;
  return Number.isInteger(r) ? String(r) : r.toFixed(2).replace(/\.?0+$/, '');
}

function fmtShortDay(dateStr: string, includeYear = false): string {
  const d = parseDateStr(dateStr);
  const base = `${d.getDate()} ${SHORT_MONTHS[d.getMonth()]}`;
  return includeYear ? `${base} ${d.getFullYear()}` : base;
}

function fmtTime(ts: number): string {
  if (!ts || !Number.isFinite(ts)) return '--:--';
  return new Date(ts).toLocaleTimeString('en-IN', { hour: 'numeric', minute: '2-digit', hour12: true });
}

function toTimeInput(ts: number): string {
  if (!ts || !Number.isFinite(ts)) return '12:00';
  const d = new Date(ts);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function combineDateTimeMs(dateStr: string, timeStr: string, fallbackTs: number): number {
  const dm = /^(\d{4})-(\d{2})-(\d{2})$/.exec(dateStr);
  const tm = /^(\d{1,2}):(\d{2})$/.exec(timeStr);
  if (!dm || !tm) return fallbackTs;
  const d = new Date(Number(dm[1]), Number(dm[2]) - 1, Number(dm[3]), Number(tm[1]), Number(tm[2]), 0, 0);
  const ms = d.getTime();
  return Number.isFinite(ms) ? ms : fallbackTs;
}

function normalizeCanonicalKey(raw: string): string {
  const s = raw.trim().toLowerCase();
  if (!s) return 'other';
  if (/\b(?:cigg?er[ae]t+e?s?|cigg?ar[ae]t+e?s?|cigrett?e?s?|cig[ae]r(?:et+e)?s?|sig[ae]r[ae]t+e?s?|cigs?)\b|സിഗരറ്റ|സിഗ്രറ്റ|സിഗറേറ്റ്/.test(s)) {
    return 'cigarette';
  }
  if (/\b(?:cold\s*boos(?:t|ts)?|coldboost|col\s*boos(?:t|ts)?)\b|കോൾഡ്\s*ബൂസ്/.test(s)) {
    return 'cold boost';
  }
  if (/\b(?:cha+ya\w*|chai\w*|chay\w*|tea)\b|ചായ/.test(s)) {
    return 'chaya';
  }
  return s;
}

function canonicalTitle(key: string, fallback: string): string {
  if (key === 'cigarette') return 'Cigarette';
  if (key === 'chaya') return 'Chaya';
  if (key === 'cold boost') return 'Cold Boost';
  const raw = fallback.trim();
  return raw ? raw.charAt(0).toUpperCase() + raw.slice(1) : 'Other';
}

function isIncome(it: ExpenseItem): boolean {
  return it.type === 'income';
}

function itemKey(it: ExpenseItem): string {
  return normalizeCanonicalKey(it.item_canonical || it.item_original || it.note || it.category || 'other');
}

function itemDisplayName(it: ExpenseItem): string {
  if (isIncome(it)) {
    const raw = (it.item_original || it.note || it.item_canonical || 'Varumaanam').trim();
    return raw ? raw.charAt(0).toUpperCase() + raw.slice(1) : 'Varumaanam';
  }
  const key = itemKey(it);
  return canonicalTitle(key, it.item_original || it.item_canonical || it.note || it.category || 'other');
}

function qtyLabel(qty: number | null | undefined, canonical: string, unit?: string): string {
  if (canonical === 'petrol' && unit === 'litre' && qty != null && qty > 0) return `${fmtQty(qty)} L`;
  if (canonical === 'petrol' && qty == null) return '';
  const q = qty == null ? 1 : qty;
  return `${fmtQty(q)} ennam`;
}

type BreakdownRow = {
  key: string;
  label: string;
  amount: number;
  qty: number;
  hasCountableQty: boolean;
  unit: string;
  count: number;
};

function buildBreakdown(items: ExpenseItem[]): BreakdownRow[] {
  const map = new Map<string, BreakdownRow>();
  for (const it of items) {
    const key = itemKey(it);
    const existing = map.get(key);
    const q = it.qty;
    const isPetrolNoLitre = key === 'petrol' && (q == null || it.unit !== 'litre');
    if (existing) {
      existing.amount += it.amount;
      existing.count += 1;
      if (!isPetrolNoLitre) {
        existing.qty += q == null ? 1 : q;
        existing.hasCountableQty = true;
      }
    } else {
      map.set(key, {
        key,
        label: canonicalTitle(key, itemDisplayName(it)),
        amount: it.amount,
        qty: isPetrolNoLitre ? 0 : (q == null ? 1 : q),
        hasCountableQty: !isPetrolNoLitre,
        unit: it.unit || '',
        count: 1,
      });
    }
  }
  return Array.from(map.values()).sort((a, b) => b.amount - a.amount);
}

async function fetchMonthsFresh(months: string[]): Promise<ExpenseItem[]> {
  const unique = Array.from(new Set(months.filter(Boolean)));
  const results = await Promise.all(unique.map((m) => listExpenses(m)));
  const byId = new Map<string, ExpenseItem>();
  for (const res of results) {
    for (const it of res.items ?? []) {
      byId.set(it.id, it);
    }
  }
  return Array.from(byId.values());
}

export function ExpensePage({ refreshKey = 0, onGoChat }: Props) {
  const [today, setToday] = useState<string>(() => kolkataTodayStr());
  const prevTodayRef = useRef<string>(today);
  const todayWeekStart = mondayOf(today);
  const todayMonth = today.slice(0, 7);

  const [tab, setTab] = useState<ExpenseViewTab>('daily');
  const [selectedDate, setSelectedDate] = useState<string>(() => kolkataTodayStr());
  const [selectedWeekStart, setSelectedWeekStart] = useState<string>(() => mondayOf(kolkataTodayStr()));
  const [selectedMonth, setSelectedMonth] = useState<string>(() => kolkataTodayStr().slice(0, 7));

  /** Recomputes actual Asia/Kolkata today; if date rolled over, advances active "today/current" selection. */
  const syncToday = useCallback((forceSnapIfOldToday = true) => {
    const nowToday = kolkataTodayStr();
    const prevToday = prevTodayRef.current;
    if (nowToday !== prevToday) {
      prevTodayRef.current = nowToday;
      const prevWeek = mondayOf(prevToday);
      const prevMonth = prevToday.slice(0, 7);
      setToday(nowToday);
      if (forceSnapIfOldToday) {
        setSelectedDate((d) => (d === prevToday || d > nowToday ? nowToday : d));
        setSelectedWeekStart((w) => (w === prevWeek || w > mondayOf(nowToday) ? mondayOf(nowToday) : w));
        setSelectedMonth((m) => (m === prevMonth || m > nowToday.slice(0, 7) ? nowToday.slice(0, 7) : m));
      }
    }
    return nowToday;
  }, []);

  const [items, setItems] = useState<ExpenseItem[]>([]);
  const [earningsTarget, setEarningsTarget] = useState<number>(1500);
  const [acctBal, setAcctBal] = useState<AccountBalanceState>({ hasBalance: false, balance: 0, ts: 0, history: [] });
  const [editAcctOpen, setEditAcctOpen] = useState(false);
  const [editAcctAmt, setEditAcctAmt] = useState('');
  const [savingAcct, setSavingAcct] = useState(false);
  const [debtSummary, setDebtSummary] = useState<DebtSummary>({
    debts: [],
    totalKodukkanund: 0,
    totalTharanund: 0,
    net: 0,
    activeCount: 0,
    settledCount: 0,
  });
  const [hideSettledDebts, setHideSettledDebts] = useState(false);
  const [debtSheetMode, setDebtSheetMode] = useState<'add' | 'edit' | null>(null);
  const [editingDebt, setEditingDebt] = useState<DebtItem | null>(null);
  const [debtPerson, setDebtPerson] = useState('');
  const [debtDir, setDebtDir] = useState<DebtDirection>('kodukkanund');
  const [debtAmt, setDebtAmt] = useState('');
  const [debtRem, setDebtRem] = useState('');
  const [debtNote, setDebtNote] = useState('');
  const [savingDebt, setSavingDebt] = useState(false);
  const [confirmDebtDelete, setConfirmDebtDelete] = useState<DebtItem | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [selectedBarKey, setSelectedBarKey] = useState<string | null>(null);

  // Edit bottom sheet state
  const [editing, setEditing] = useState<ExpenseItem | null>(null);
  const [editName, setEditName] = useState('');
  const [editQty, setEditQty] = useState(1);
  const [editAmount, setEditAmount] = useState('');
  const [editDate, setEditDate] = useState('');
  const [editTime, setEditTime] = useState('');
  const [editUnitRate, setEditUnitRate] = useState<number | null>(null);
  const [saving, setSaving] = useState(false);
  const [confirmTarget, setConfirmTarget] = useState<ExpenseItem | null>(null);

  // Swipe-left delete state for Daily entry rows
  const [swipedId, setSwipedId] = useState<string | null>(null);
  const [dragState, setDragState] = useState<{ id: string; x: number } | null>(null);
  const touchRef = useRef<{ id: string; startX: number; startY: number; baseOffset: number; locked: 'h' | 'v' | null } | null>(null);

  // Toast message
  const [toast, setToast] = useState('');
  const toastTimer = useRef<number | null>(null);

  const showToast = useCallback((msg: string) => {
    setToast(msg);
    if (toastTimer.current) window.clearTimeout(toastTimer.current);
    toastTimer.current = window.setTimeout(() => setToast(''), 2400);
  }, []);

  useEffect(() => {
    return () => {
      if (toastTimer.current) window.clearTimeout(toastTimer.current);
    };
  }, []);

  // Determine exact period range & months to fetch freshly from DB (zero cached totals).
  const weekDays = useMemo(() => {
    return Array.from({ length: 7 }, (_, i) => addDays(selectedWeekStart, i));
  }, [selectedWeekStart]);
  const selectedWeekEnd = weekDays[6];

  const monthsNeeded = useMemo(() => {
    if (tab === 'daily') return [selectedDate.slice(0, 7)];
    if (tab === 'weekly') return [selectedWeekStart.slice(0, 7), selectedWeekEnd.slice(0, 7)];
    return [selectedMonth];
  }, [tab, selectedDate, selectedWeekStart, selectedWeekEnd, selectedMonth]);

  const loadPeriod = useCallback(async () => {
    syncToday(true);
    setLoading(true);
    setError('');
    try {
      const [all, cfg, balState, debtsState] = await Promise.all([
        fetchMonthsFresh(monthsNeeded),
        getBriefingConfig().catch(() => null),
        getAccountBalance().catch(() => null),
        listDebts().catch(() => null),
      ]);
      if (cfg && Number.isFinite(cfg.earningsTarget) && cfg.earningsTarget > 0) {
        setEarningsTarget(cfg.earningsTarget);
      }
      if (balState) {
        setAcctBal(balState);
      }
      if (debtsState) {
        setDebtSummary(debtsState);
      }
      const filtered =
        tab === 'daily'
          ? all.filter((it) => it.date === selectedDate)
          : tab === 'weekly'
          ? all.filter((it) => it.date >= selectedWeekStart && it.date <= selectedWeekEnd)
          : all.filter((it) => it.date.startsWith(selectedMonth));
      filtered.sort((a, b) => b.ts - a.ts);
      setItems(filtered);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
      setItems([]);
    } finally {
      setLoading(false);
    }
  }, [syncToday, monthsNeeded, tab, selectedDate, selectedWeekStart, selectedWeekEnd, selectedMonth]);

  // Reload & recompute today whenever tab, period, or external refreshKey (tab switch / voice add) changes.
  useEffect(() => {
    syncToday(true);
    setSelectedBarKey(null);
    setSwipedId(null);
    setDragState(null);
    void loadPeriod();
  }, [syncToday, loadPeriod, refreshKey]);

  // Recompute today and reload on app resume, window focus, and midnight rollover while open.
  useEffect(() => {
    const onVis = () => {
      if (document.visibilityState === 'visible') {
        syncToday(true);
        void loadPeriod();
      }
    };
    const onFocus = () => {
      syncToday(true);
      void loadPeriod();
    };
    const iv = window.setInterval(() => {
      syncToday(true);
    }, 30_000);
    document.addEventListener('visibilitychange', onVis);
    window.addEventListener('focus', onFocus);
    return () => {
      window.clearInterval(iv);
      document.removeEventListener('visibilitychange', onVis);
      window.removeEventListener('focus', onFocus);
    };
  }, [syncToday, loadPeriod]);

  // Computed metrics strictly from the freshly fetched period entries.
  const expenseItems = useMemo(() => items.filter((it) => !isIncome(it)), [items]);
  const incomeItems = useMemo(() => items.filter((it) => isIncome(it)), [items]);
  const periodTotal = useMemo(() => expenseItems.reduce((s, it) => s + it.amount, 0), [expenseItems]);
  const incomeTotal = useMemo(() => incomeItems.reduce((s, it) => s + it.amount, 0), [incomeItems]);
  const balance = incomeTotal - periodTotal;
  const entryCount = items.length;
  const targetPct = earningsTarget > 0 ? Math.round((incomeTotal / earningsTarget) * 100) : 0;

  const dailyAverage = useMemo(() => {
    if (tab === 'daily') return null;
    if (tab === 'weekly') {
      if (selectedWeekStart === todayWeekStart) {
        const idx = weekDays.indexOf(today);
        const elapsed = idx >= 0 ? idx + 1 : 7;
        return Math.round(periodTotal / Math.max(1, Math.min(7, elapsed)));
      }
      return Math.round(periodTotal / 7);
    }
    const dim = daysInMonth(selectedMonth);
    if (selectedMonth === todayMonth) {
      const elapsed = Number(today.slice(8, 10)) || 1;
      return Math.round(periodTotal / Math.max(1, Math.min(dim, elapsed)));
    }
    return Math.round(periodTotal / dim);
  }, [tab, selectedWeekStart, todayWeekStart, weekDays, today, periodTotal, selectedMonth, todayMonth]);

  const breakdown = useMemo(() => buildBreakdown(expenseItems), [expenseItems]);
  const maxBreakdown = breakdown[0]?.amount ?? 0;

  // Weekly day buckets (Mon–Sun): bars = expense totals, green dot = income > 0
  const weeklyBuckets = useMemo(() => {
    const totals = new Map<string, number>();
    const incTotals = new Map<string, number>();
    const counts = new Map<string, number>();
    for (const it of items) {
      if (isIncome(it)) {
        incTotals.set(it.date, (incTotals.get(it.date) ?? 0) + it.amount);
      } else {
        totals.set(it.date, (totals.get(it.date) ?? 0) + it.amount);
        counts.set(it.date, (counts.get(it.date) ?? 0) + 1);
      }
    }
    return weekDays.map((d, i) => ({
      date: d,
      label: WEEKDAYS[i],
      total: totals.get(d) ?? 0,
      income: incTotals.get(d) ?? 0,
      count: counts.get(d) ?? 0,
      isToday: d === today,
    }));
  }, [items, weekDays, today]);
  const maxWeeklyDay = Math.max(0, ...weeklyBuckets.map((b) => b.total));

  // Monthly day buckets + top spending day + week rows (Mon–Sun overlapping the month)
  const monthlyBuckets = useMemo(() => {
    const dim = daysInMonth(selectedMonth);
    const totals = new Map<string, number>();
    const incTotals = new Map<string, number>();
    for (const it of items) {
      if (isIncome(it)) {
        incTotals.set(it.date, (incTotals.get(it.date) ?? 0) + it.amount);
      } else {
        totals.set(it.date, (totals.get(it.date) ?? 0) + it.amount);
      }
    }
    return Array.from({ length: dim }, (_, i) => {
      const d = `${selectedMonth}-${pad2(i + 1)}`;
      return {
        date: d,
        day: i + 1,
        total: totals.get(d) ?? 0,
        income: incTotals.get(d) ?? 0,
        isToday: d === today,
      };
    });
  }, [items, selectedMonth, today]);
  const maxMonthlyDay = Math.max(0, ...monthlyBuckets.map((b) => b.total));

  const topSpendingDay = useMemo(() => {
    let best: { date: string; total: number } | null = null;
    for (const b of monthlyBuckets) {
      if (b.total > 0 && (!best || b.total > best.total)) {
        best = { date: b.date, total: b.total };
      }
    }
    return best;
  }, [monthlyBuckets]);

  const monthWeeks = useMemo(() => {
    const dim = daysInMonth(selectedMonth);
    const firstDay = `${selectedMonth}-01`;
    const lastDay = `${selectedMonth}-${pad2(dim)}`;
    const weeks: Array<{ weekStart: string; weekEnd: string; total: number; income: number; count: number; label: string }> = [];
    let cur = mondayOf(firstDay);
    while (cur <= lastDay) {
      const end = addDays(cur, 6);
      const matching = items.filter((it) => it.date >= cur && it.date <= end);
      const total = matching.filter((it) => !isIncome(it)).reduce((s, it) => s + it.amount, 0);
      const income = matching.filter((it) => isIncome(it)).reduce((s, it) => s + it.amount, 0);
      weeks.push({
        weekStart: cur,
        weekEnd: end,
        total,
        income,
        count: matching.length,
        label: `${fmtShortDay(cur)} - ${fmtShortDay(end)}`,
      });
      cur = addDays(cur, 7);
    }
    return weeks;
  }, [items, selectedMonth]);

  // Period labels and arrow guards
  const periodLabel = useMemo(() => {
    const curYear = Number(today.slice(0, 4));
    if (tab === 'daily') {
      const yesterday = addDays(today, -1);
      const y = Number(selectedDate.slice(0, 4));
      if (selectedDate === today) return `Innu, ${fmtShortDay(selectedDate)}`;
      if (selectedDate === yesterday) return `Innau, ${fmtShortDay(selectedDate)}`;
      return fmtShortDay(selectedDate, y !== curYear);
    }
    if (tab === 'weekly') {
      const ys = Number(selectedWeekStart.slice(0, 4));
      const ye = Number(selectedWeekEnd.slice(0, 4));
      if (ys !== ye) return `${fmtShortDay(selectedWeekStart, true)} - ${fmtShortDay(selectedWeekEnd, true)}`;
      return `${fmtShortDay(selectedWeekStart)} - ${fmtShortDay(selectedWeekEnd, ye !== curYear)}`;
    }
    const [y, m] = selectedMonth.split('-').map(Number);
    return `${FULL_MONTHS[m - 1]} ${y}`;
  }, [tab, selectedDate, selectedWeekStart, selectedWeekEnd, selectedMonth, today]);

  const canGoNext =
    tab === 'daily'
      ? selectedDate < today
      : tab === 'weekly'
      ? selectedWeekStart < todayWeekStart
      : selectedMonth < todayMonth;

  const shiftPeriod = (dir: -1 | 1) => {
    syncToday(true);
    if (dir === 1 && !canGoNext) return;
    if (tab === 'daily') setSelectedDate((d) => addDays(d, dir));
    else if (tab === 'weekly') setSelectedWeekStart((w) => addDays(w, dir * 7));
    else setSelectedMonth((m) => addMonths(m, dir));
  };

  // Edit bottom sheet actions
  const openEdit = (it: ExpenseItem) => {
    setSwipedId(null);
    const q = it.qty != null && it.qty > 0 ? it.qty : 1;
    setEditing(it);
    setEditName(it.item_original || it.item_canonical || it.note || '');
    setEditQty(q);
    setEditAmount(fmtAmountPlain(it.amount));
    setEditDate(it.date || today);
    setEditTime(toTimeInput(it.ts));
    setEditUnitRate(q > 0 && it.amount > 0 ? it.amount / q : null);
    setConfirmTarget(null);
  };

  const closeEdit = () => {
    setEditing(null);
    setConfirmTarget(null);
    setSaving(false);
  };

  const stepQty = (delta: number) => {
    // Editing qty does NOT auto-change amount unless user taps "rate vechu calculate"!
    setEditQty((q) => Math.max(1, Math.round((q + delta) * 100) / 100));
  };

  const calculateByRate = () => {
    if (editUnitRate == null || editUnitRate <= 0) return;
    const calc = Math.round(editQty * editUnitRate * 100) / 100;
    setEditAmount(fmtAmountPlain(calc));
  };

  const saveEdit = async () => {
    if (!editing || saving) return;
    const amt = Number(editAmount);
    if (!Number.isFinite(amt) || amt < 0) {
      showToast('Valid amount kodukku');
      return;
    }
    const editingIncome = isIncome(editing);
    const cleanName = editName.trim() || (editingIncome ? (editing.item_original || 'Varumaanam') : (editing.item_original || editing.item_canonical || editing.note));
    const newTs = combineDateTimeMs(editDate, editTime, editing.ts);
    const keepNullPetrolQty = editing.item_canonical === 'petrol' && editing.qty == null && editing.unit !== 'litre';
    setSaving(true);
    try {
      await updateExpense(
        editing.id,
        amt,
        editingIncome ? 'income' : editing.category,
        cleanName,
        editDate || editing.date,
        editingIncome || keepNullPetrolQty ? undefined : editQty,
        newTs,
        editingIncome ? 'income' : 'expense',
      );
      closeEdit();
      await loadPeriod();
      showToast('Update cheythu');
    } catch (e) {
      setSaving(false);
      showToast(e instanceof Error ? e.message : 'Update failed');
    }
  };

  const doDelete = async () => {
    if (!confirmTarget || saving) return;
    const targetId = confirmTarget.id;
    setSaving(true);
    try {
      await deleteExpense(targetId);
      setConfirmTarget(null);
      setSwipedId(null);
      if (editing?.id === targetId) setEditing(null);
      setSaving(false);
      await loadPeriod();
      showToast('Delete cheythu');
    } catch (e) {
      setSaving(false);
      showToast(e instanceof Error ? e.message : 'Delete failed');
    }
  };

  const openAcctEdit = () => {
    setEditAcctAmt(acctBal.hasBalance ? fmtAmountPlain(acctBal.balance) : '');
    setEditAcctOpen(true);
  };

  const saveAcctEdit = async () => {
    if (savingAcct) return;
    const val = Number(editAcctAmt);
    if (!Number.isFinite(val) || val < 0) {
      showToast('Valid amount kodukku');
      return;
    }
    setSavingAcct(true);
    try {
      const updated = await setAccountBalance(val, 'set');
      setAcctBal(updated);
      setEditAcctOpen(false);
      showToast(`Note cheythu. Account balance: ${fmtAmount(updated.balance)} roopa.`);
    } catch (e) {
      showToast(e instanceof Error ? e.message : 'Save failed');
    } finally {
      setSavingAcct(false);
    }
  };

  const openAddDebt = () => {
    setEditingDebt(null);
    setDebtPerson('');
    setDebtDir('kodukkanund');
    setDebtAmt('');
    setDebtRem('');
    setDebtNote('');
    setDebtSheetMode('add');
  };

  const openEditDebt = (d: DebtItem) => {
    setEditingDebt(d);
    setDebtPerson(d.person);
    setDebtDir(d.direction);
    setDebtAmt(fmtAmountPlain(d.amount));
    setDebtRem(fmtAmountPlain(d.remaining));
    setDebtNote(d.note || '');
    setDebtSheetMode('edit');
  };

  const closeDebtSheet = () => {
    setDebtSheetMode(null);
    setEditingDebt(null);
    setSavingDebt(false);
  };

  const saveDebtSheet = async () => {
    if (savingDebt) return;
    const person = debtPerson.trim();
    const amt = Number(debtAmt);
    if (!person) {
      showToast('Peru kodukku');
      return;
    }
    if (!Number.isFinite(amt) || amt <= 0) {
      showToast('Valid amount kodukku');
      return;
    }
    setSavingDebt(true);
    try {
      if (debtSheetMode === 'add') {
        const res = await addDebt(person, debtDir, amt, debtNote.trim());
        setDebtSummary(res);
        closeDebtSheet();
        showToast('Kadam note cheythu');
      } else if (editingDebt) {
        const remVal = Number(debtRem);
        const finalRem = Number.isFinite(remVal) && remVal >= 0 ? remVal : editingDebt.remaining;
        const res = await updateDebt({
          id: editingDebt.id,
          person,
          direction: debtDir,
          amount: amt,
          remaining: finalRem,
          note: debtNote.trim(),
          settled: finalRem <= 0.001,
        });
        setDebtSummary(res);
        closeDebtSheet();
        showToast('Kadam update cheythu');
      }
    } catch (e) {
      setSavingDebt(false);
      showToast(e instanceof Error ? e.message : 'Save failed');
    }
  };

  const doSettleDebt = async (d: DebtItem) => {
    if (savingDebt) return;
    setSavingDebt(true);
    try {
      const res = await settleDebt(d.id);
      setDebtSummary(res);
      closeDebtSheet();
      showToast(`${d.person}-inte kadam settled`);
    } catch (e) {
      setSavingDebt(false);
      showToast(e instanceof Error ? e.message : 'Settle failed');
    }
  };

  const doReopenDebt = async (d: DebtItem) => {
    if (savingDebt) return;
    setSavingDebt(true);
    try {
      const res = await updateDebt({
        id: d.id,
        remaining: d.amount,
        settled: false,
      });
      setDebtSummary(res);
      closeDebtSheet();
      showToast('Kadam reopen cheythu');
    } catch (e) {
      setSavingDebt(false);
      showToast(e instanceof Error ? e.message : 'Update failed');
    }
  };

  const doDeleteDebt = async () => {
    if (!confirmDebtDelete || savingDebt) return;
    setSavingDebt(true);
    try {
      const res = await deleteDebt(confirmDebtDelete.id);
      setDebtSummary(res);
      setConfirmDebtDelete(null);
      if (editingDebt?.id === confirmDebtDelete.id) closeDebtSheet();
      else setSavingDebt(false);
      showToast('Kadam delete cheythu');
    } catch (e) {
      setSavingDebt(false);
      showToast(e instanceof Error ? e.message : 'Delete failed');
    }
  };

  const SWIPE_WIDTH = 88;
  const onRowTouchStart = (id: string, e: TouchEvent) => {
    const t = e.touches[0];
    if (!t) return;
    if (swipedId && swipedId !== id) setSwipedId(null);
    touchRef.current = {
      id,
      startX: t.clientX,
      startY: t.clientY,
      baseOffset: swipedId === id ? -SWIPE_WIDTH : 0,
      locked: null,
    };
  };

  const onRowTouchMove = (id: string, e: TouchEvent) => {
    const st = touchRef.current;
    const t = e.touches[0];
    if (!st || !t || st.id !== id) return;
    const dx = t.clientX - st.startX;
    const dy = t.clientY - st.startY;
    if (!st.locked) {
      if (Math.abs(dx) < 8 && Math.abs(dy) < 8) return;
      st.locked = Math.abs(dx) > Math.abs(dy) ? 'h' : 'v';
    }
    if (st.locked !== 'h') return;
    const nextX = Math.max(-SWIPE_WIDTH - 12, Math.min(0, st.baseOffset + dx));
    setDragState({ id, x: nextX });
  };

  const onRowTouchEnd = (id: string) => {
    const st = touchRef.current;
    touchRef.current = null;
    if (!st || st.id !== id) return;
    if (st.locked === 'h' && dragState?.id === id) {
      if (dragState.x <= -44) setSwipedId(id);
      else setSwipedId(null);
    }
    setDragState(null);
  };

  const jumpToDaily = (dateStr: string) => {
    setSelectedDate(dateStr);
    setTab('daily');
  };

  const jumpToWeekly = (weekStart: string) => {
    setSelectedWeekStart(weekStart > todayWeekStart ? todayWeekStart : weekStart);
    setTab('weekly');
  };

  const renderBreakdown = () => {
    if (breakdown.length === 0) return null;
    return (
      <section className="ex-card">
      <div className="ex-sec-head">
        <h3>Item breakdown</h3>
        <span>{breakdown.length} items</span>
      </div>
      <div className="ex-bd-list">
        {breakdown.map((b) => {
          const pct = maxBreakdown > 0 ? Math.max(4, Math.round((b.amount / maxBreakdown) * 100)) : 0;
          const sharePct = periodTotal > 0 ? Math.round((b.amount / periodTotal) * 100) : 0;
          const qTxt = b.hasCountableQty ? (b.key === 'petrol' && b.unit === 'litre' ? `${fmtQty(b.qty)} L` : `${fmtQty(b.qty)} ennam`) : '';
          return (
            <div key={b.key} className="ex-bd-row">
              <div className="ex-bd-top">
                <span className="ex-bd-name">
                  <b>{b.label}</b>
                  {qTxt && <small>{qTxt}</small>}
                </span>
                <span className="ex-bd-amt">
                  <b>{fmtAmount(b.amount)} roopa</b>
                  <small>{sharePct}%</small>
                </span>
              </div>
              <div className="ex-bar-track">
                <div className="ex-bar-fill" style={{ width: `${pct}%` }} />
              </div>
            </div>
          );
        })}
      </div>
    </section>
    );
  };

  return (
    <>
      <div className="ex-page" role="region" aria-label="Expense tracker">
        <style>{EXP_CSS}</style>

      <header className="ex-head">
        <h2>Expense</h2>
        <button
          type="button"
          className="ex-ico"
          onClick={() => void loadPeriod()}
          aria-label="Refresh expenses"
        >
          <RefreshCw size={18} className={loading ? 'ex-spin' : ''} />
        </button>
      </header>

      {/* Top segmented tabs: Daily | Weekly | Monthly */}
      <div className="ex-seg" role="tablist" aria-label="Expense period">
        {(['daily', 'weekly', 'monthly'] as const).map((t) => (
          <button
            key={t}
            type="button"
            role="tab"
            aria-selected={tab === t}
            onClick={() => setTab(t)}
          >
            {{ daily: 'Daily', weekly: 'Weekly', monthly: 'Monthly' }[t]}
          </button>
        ))}
      </div>

      {/* Period selector with < > arrows */}
      <div className="ex-period">
        <button type="button" className="ex-arrow" onClick={() => shiftPeriod(-1)} aria-label="Previous period">
          <ChevronLeft size={20} />
        </button>
        <strong className="ex-period-label">{periodLabel}</strong>
        <button
          type="button"
          className="ex-arrow"
          onClick={() => shiftPeriod(1)}
          disabled={!canGoNext}
          aria-label="Next period"
        >
          <ChevronRight size={20} />
        </button>
      </div>

      <div className="ex-scroll">
        {/* Summary card */}
        <section className="ex-summary">
          {tab === 'daily' ? (
            <>
              <div className="ex-tri">
                <div className="ex-tri-col">
                  <span className="ex-total-lbl">Varumaanam</span>
                  <strong className="ex-tri-val ex-inc-txt">+{fmtAmount(incomeTotal)}</strong>
                </div>
                <div className="ex-tri-col">
                  <span className="ex-total-lbl">Chilavu</span>
                  <strong className="ex-tri-val">{fmtAmount(periodTotal)}</strong>
                </div>
                <div className="ex-tri-col">
                  <span className="ex-total-lbl">Baakki</span>
                  <strong className={`ex-tri-val ${balance >= 0 ? 'ex-inc-txt' : 'ex-bal-neg'}`}>
                    {balance >= 0 ? '' : '-'}{fmtAmount(Math.abs(balance))}
                  </strong>
                </div>
              </div>
              {earningsTarget > 0 && (
                <div className="ex-target">
                  <div className="ex-target-head">
                    <span>Target {fmtWholeRupee(earningsTarget)}: {fmtWholeRupee(incomeTotal)}/{fmtWholeRupee(earningsTarget)}</span>
                    <b>{targetPct}%</b>
                  </div>
                  <div className="ex-target-track">
                    <div
                      className="ex-target-fill"
                      style={{ width: `${Math.max(0, Math.min(100, targetPct))}%` }}
                    />
                  </div>
                </div>
              )}
              <div className="ex-summary-meta">
                <span>{entryCount} {entryCount === 1 ? 'entry' : 'entries'}</span>
              </div>
            </>
          ) : (
            <>
              <div className="ex-wm-top">
                <div>
                  <div className="ex-total-lbl">
                    {tab === 'weekly' ? 'Ee aazhcha chilavu' : 'Ee maasam chilavu'}
                  </div>
                  <div className="ex-total-big">₹{fmtAmount(periodTotal)}</div>
                </div>
                <div className="ex-wm-net">
                  <span className="ex-inc-txt">Varumaanam +{fmtAmount(incomeTotal)}</span>
                  <span className={balance >= 0 ? 'ex-inc-txt' : 'ex-bal-neg'}>
                    Baakki {balance >= 0 ? '' : '-'}{fmtAmount(Math.abs(balance))}
                  </span>
                </div>
              </div>
              <div className="ex-summary-meta">
                <span>{entryCount} {entryCount === 1 ? 'entry' : 'entries'}</span>
                {dailyAverage !== null && (
                  <span>Daily avg: {fmtWholeRupee(dailyAverage)} roopa</span>
                )}
              </div>
              {tab === 'monthly' && topSpendingDay && (
                <div className="ex-top-day">
                  Kooduthal chilavu: {fmtShortDay(topSpendingDay.date)}, {fmtAmount(topSpendingDay.total)} roopa
                </div>
              )}
            </>
          )}
        </section>

        {tab === 'daily' && (
          <>
            <button
              type="button"
              className="ex-acct-row"
              onClick={openAcctEdit}
              aria-label="Edit account balance"
            >
              <span className="ex-acct-left">
                {acctBal.hasBalance
                  ? `Account balance: ${fmtAmount(acctBal.balance)} · ${fmtTime(acctBal.ts)}`
                  : 'Account balance: Note cheythittilla'}
              </span>
              <ChevronRight size={16} className="ex-acct-chev" aria-hidden />
            </button>

            <section className="ex-card ex-kadam-card" aria-label="Kadam">
              <div className="ex-sec-head ex-kadam-head">
                <div className="ex-kadam-title">
                  <h3>Kadam</h3>
                  {debtSummary.activeCount > 0 && (
                    <span className={`ex-kadam-net ${debtSummary.net >= 0 ? 'pos' : 'neg'}`}>
                      {debtSummary.net > 0
                        ? `+${fmtAmount(debtSummary.net)} tharanund`
                        : debtSummary.net < 0
                        ? `-${fmtAmount(Math.abs(debtSummary.net))} kodukkanund`
                        : 'Net 0'}
                    </span>
                  )}
                </div>
                <div className="ex-kadam-head-btns">
                  {debtSummary.settledCount > 0 && (
                    <button
                      type="button"
                      className="ex-kadam-toggle"
                      onClick={() => setHideSettledDebts((v) => !v)}
                    >
                      {hideSettledDebts ? `Show settled (${debtSummary.settledCount})` : 'Hide settled'}
                    </button>
                  )}
                  <button
                    type="button"
                    className="ex-kadam-add-btn"
                    onClick={openAddDebt}
                  >
                    + Add
                  </button>
                </div>
              </div>

              {debtSummary.activeCount > 0 && (
                <div className="ex-kadam-totals">
                  <span className="ex-kadam-tot-out">Kodukkanund: ₹{fmtAmount(debtSummary.totalKodukkanund)}</span>
                  <span className="ex-kadam-tot-in">Tharanund: ₹{fmtAmount(debtSummary.totalTharanund)}</span>
                </div>
              )}

              {(() => {
                const visible = hideSettledDebts
                  ? debtSummary.debts.filter((d) => !d.settled)
                  : debtSummary.debts;
                if (visible.length === 0) {
                  return (
                    <div className="ex-kadam-empty">
                      {debtSummary.settledCount > 0 && hideSettledDebts
                        ? 'Active kadam onnumilla'
                        : 'Kadam onnumilla'}
                    </div>
                  );
                }
                const activeRows = visible.filter((d) => !d.settled);
                const settledRows = visible.filter((d) => d.settled);
                return (
                  <div className="ex-kadam-list">
                    {activeRows.map((d) => {
                      const isIn = d.direction === 'tharanund';
                      const isPartial = d.remaining < d.amount - 0.001;
                      return (
                        <button
                          key={d.id}
                          type="button"
                          className="ex-kadam-row"
                          onClick={() => openEditDebt(d)}
                        >
                          <span className={`ex-kadam-arrow ${isIn ? 'in' : 'out'}`} aria-hidden>
                            {isIn ? '↙' : '↗'}
                          </span>
                          <span className="ex-kadam-info">
                            <b>{d.person}</b>
                            <small>
                              {isIn ? 'Enikku tharanund' : 'Kodukkanund'}
                              {d.note ? ` · ${d.note}` : ''}
                            </small>
                          </span>
                          <span className={`ex-kadam-amt ${isIn ? 'in' : 'out'}`}>
                            <b>₹{fmtAmount(d.remaining)}</b>
                            {isPartial && <small>/ ₹{fmtAmount(d.amount)}</small>}
                          </span>
                        </button>
                      );
                    })}
                    {settledRows.map((d) => {
                      const isIn = d.direction === 'tharanund';
                      return (
                        <button
                          key={d.id}
                          type="button"
                          className="ex-kadam-row settled"
                          onClick={() => openEditDebt(d)}
                        >
                          <span className="ex-kadam-arrow done" aria-hidden>
                            {isIn ? '↙' : '↗'}
                          </span>
                          <span className="ex-kadam-info">
                            <b>{d.person}</b>
                            <small>Settled{d.note ? ` · ${d.note}` : ''}</small>
                          </span>
                          <span className="ex-kadam-amt done">
                            <b>₹{fmtAmount(d.amount)}</b>
                          </span>
                        </button>
                      );
                    })}
                  </div>
                );
              })()}
            </section>
          </>
        )}

        {loading && <div className="ex-loading">Loading…</div>}
        {error && !loading && <div className="ex-error">{error}</div>}

        {!loading && items.length === 0 && (
          <section className="ex-empty">
            <p>Ee period-il chilavu onnum illa</p>
            <button type="button" className="ex-cta" onClick={onGoChat}>
              Chat-il add cheyyu
            </button>
          </section>
        )}

        {/* DAILY VIEW */}
        {!loading && tab === 'daily' && items.length > 0 && (
          <>
            <section className="ex-card">
              <div className="ex-date-hdr">{periodLabel}</div>
              <div className="ex-entries">
                {items.map((it) => {
                  const inc = isIncome(it);
                  const q = inc ? '' : qtyLabel(it.qty, itemKey(it), it.unit);
                  const isDragging = dragState?.id === it.id;
                  const isOpen = swipedId === it.id;
                  const offsetX = isDragging ? dragState.x : isOpen ? -SWIPE_WIDTH : 0;
                  return (
                    <div
                      key={it.id}
                      className="ex-swipe-wrap"
                      onTouchStart={(e) => onRowTouchStart(it.id, e)}
                      onTouchMove={(e) => onRowTouchMove(it.id, e)}
                      onTouchEnd={() => onRowTouchEnd(it.id)}
                      onTouchCancel={() => onRowTouchEnd(it.id)}
                    >
                      <button
                        type="button"
                        className="ex-swipe-del"
                        aria-label={`Delete ${itemDisplayName(it)}`}
                        onClick={() => setConfirmTarget(it)}
                      >
                        <Trash2 size={16} />
                        <span>Delete</span>
                      </button>
                      <button
                        type="button"
                        className={`ex-entry-row ex-swipe-fg${inc ? ' income' : ''}${isDragging ? ' dragging' : ''}`}
                        style={{ transform: `translateX(${offsetX}px)` }}
                        onClick={() => {
                          if (isOpen) {
                            setSwipedId(null);
                            return;
                          }
                          openEdit(it);
                        }}
                      >
                        <span className="ex-e-time">{fmtTime(it.ts)}</span>
                        <span className="ex-e-item">{itemDisplayName(it)}</span>
                        <span className="ex-e-qty">{q}</span>
                        <span className={`ex-e-amt${inc ? ' ex-inc-txt' : ''}`}>
                          {inc ? `+${fmtAmount(it.amount)}` : `${fmtAmount(it.amount)} roopa`}
                        </span>
                      </button>
                    </div>
                  );
                })}
              </div>
            </section>
            {renderBreakdown()}
          </>
        )}

        {/* WEEKLY VIEW */}
        {!loading && tab === 'weekly' && items.length > 0 && (
          <>
            <section className="ex-card">
              <div className="ex-sec-head">
                <h3>Mon – Sun</h3>
                <span>
                  {selectedBarKey
                    ? (() => {
                        const hit = weeklyBuckets.find((b) => b.date === selectedBarKey);
                        if (!hit) return 'Tap a bar';
                        const incNote = hit.income > 0 ? ` · +${fmtWholeRupee(hit.income)}` : '';
                        return `${hit.label} ${fmtShortDay(hit.date)}: ${fmtWholeRupee(hit.total)} roopa${incNote}`;
                      })()
                    : 'Tap a bar'}
                </span>
              </div>
              <div className="ex-w-chart">
                {weeklyBuckets.map((b) => {
                  const hasSpend = b.total > 0 && maxWeeklyDay > 0;
                  const hStyle = hasSpend
                    ? { height: `${Math.max(8, Math.round((b.total / maxWeeklyDay) * 100))}%` }
                    : { height: '4px' };
                  const active = selectedBarKey === b.date;
                  return (
                    <button
                      key={b.date}
                      type="button"
                      className={`ex-w-col${b.isToday ? ' today' : ''}${active ? ' active' : ''}${hasSpend ? '' : ' zero'}`}
                      onClick={() => setSelectedBarKey(active ? null : b.date)}
                      aria-label={`${b.label}: ${fmtWholeRupee(b.total)} roopa`}
                    >
                      <span className="ex-w-val">
                        {b.income > 0 && <span className="ex-inc-dot" aria-label="Has income" />}
                        {hasSpend ? fmtBarCompact(b.total) : ''}
                      </span>
                      <div className="ex-w-track">
                        <div className="ex-w-bar" style={hStyle} />
                      </div>
                      <span className="ex-w-lbl">{b.label}</span>
                    </button>
                  );
                })}
              </div>
            </section>

            <section className="ex-card">
              <div className="ex-day-list">
                {weeklyBuckets.map((b) => (
                  <button
                    key={b.date}
                    type="button"
                    className={`ex-day-row${b.isToday ? ' today' : ''}`}
                    onClick={() => jumpToDaily(b.date)}
                  >
                    <span className="ex-d-left">
                      <b>{b.label}</b>
                      <small>{fmtShortDay(b.date)}</small>
                    </span>
                    <span className="ex-d-right">
                      {b.income > 0 && <small className="ex-inc-txt">+{fmtWholeRupee(b.income)}</small>}
                      <b>₹{fmtAmount(b.total)}</b>
                      <ChevronRight size={16} />
                    </span>
                  </button>
                ))}
              </div>
            </section>

            {renderBreakdown()}
          </>
        )}

        {/* MONTHLY VIEW */}
        {!loading && tab === 'monthly' && items.length > 0 && (
          <>
            <section className="ex-card">
              <div className="ex-sec-head">
                <h3>Daily spend</h3>
                <span>
                  {selectedBarKey
                    ? (() => {
                        const hit = monthlyBuckets.find((b) => b.date === selectedBarKey);
                        if (!hit) return 'Tap a bar';
                        const incNote = hit.income > 0 ? ` · +${fmtWholeRupee(hit.income)}` : '';
                        return `${fmtShortDay(hit.date)}: ${fmtWholeRupee(hit.total)} roopa${incNote}`;
                      })()
                    : 'Tap a bar'}
                </span>
              </div>
              <div className="ex-m-chart">
                {monthlyBuckets.map((b) => {
                  const hasSpend = b.total > 0 && maxMonthlyDay > 0;
                  const hStyle = hasSpend
                    ? { height: `${Math.max(8, Math.round((b.total / maxMonthlyDay) * 100))}%` }
                    : { height: '4px' };
                  const active = selectedBarKey === b.date;
                  return (
                    <button
                      key={b.date}
                      type="button"
                      className={`ex-m-col${b.isToday ? ' today' : ''}${active ? ' active' : ''}${hasSpend ? '' : ' zero'}`}
                      onClick={() => setSelectedBarKey(active ? null : b.date)}
                      aria-label={`${fmtShortDay(b.date)}: ${fmtWholeRupee(b.total)} roopa`}
                    >
                      <span className="ex-m-val">
                        {hasSpend && active ? fmtBarCompact(b.total) : b.income > 0 ? <span className="ex-inc-dot sm" /> : ''}
                      </span>
                      <div className="ex-m-track">
                        <div className="ex-m-bar" style={hStyle} />
                      </div>
                      <span className="ex-m-lbl">{b.day === 1 || b.day % 5 === 0 || b.isToday ? b.day : ''}</span>
                    </button>
                  );
                })}
              </div>
            </section>

            <section className="ex-card">
              <div className="ex-sec-head">
                <h3>Weeks (Mon–Sun)</h3>
                <span>Tap to open</span>
              </div>
              <div className="ex-day-list">
                {monthWeeks.map((w) => (
                  <button
                    key={w.weekStart}
                    type="button"
                    className="ex-day-row"
                    onClick={() => jumpToWeekly(w.weekStart)}
                  >
                    <span className="ex-d-left">
                      <b>{w.label}</b>
                      <small>{w.count} {w.count === 1 ? 'entry' : 'entries'}</small>
                    </span>
                    <span className="ex-d-right">
                      {w.income > 0 && <small className="ex-inc-txt">+{fmtWholeRupee(w.income)}</small>}
                      <b>₹{fmtAmount(w.total)}</b>
                      <ChevronRight size={16} />
                    </span>
                  </button>
                ))}
              </div>
            </section>

            {renderBreakdown()}
          </>
        )}
      </div>
      </div>

      {/* Toast */}
      {toast && (
        <div className="ex-toast" role="status" aria-live="polite">
          {toast}
        </div>
      )}

      {/* EDIT BOTTOM SHEET */}
      {editing && (() => {
        const editingIncome = isIncome(editing);
        const hideQty = editingIncome || (editing.item_canonical === 'petrol' && editing.qty == null && editing.unit !== 'litre');
        return (
          <div className="ex-scrim" onClick={closeEdit}>
            <section
              className="ex-sheet"
              role="dialog"
              aria-modal="true"
              aria-label={editingIncome ? 'Edit income' : 'Edit expense'}
              onClick={(e) => e.stopPropagation()}
            >
              <header className="ex-sheet-head">
                <h3>{editingIncome ? 'Edit income' : 'Edit expense'}</h3>
                <button type="button" className="ex-ico" onClick={closeEdit} aria-label="Close edit sheet">
                  <X size={20} />
                </button>
              </header>

              <div className="ex-field">
                <label htmlFor="ex-edit-name">{editingIncome ? 'Source' : 'Item name'}</label>
                <input
                  id="ex-edit-name"
                  type="text"
                  value={editName}
                  onChange={(e) => setEditName(e.target.value)}
                />
              </div>

              {!hideQty && (
                <div className="ex-field">
                  <label>Quantity</label>
                  <div className="ex-stepper">
                    <button type="button" onClick={() => stepQty(-1)} aria-label="Decrease quantity">−</button>
                    <span>{fmtQty(editQty)}</span>
                    <button type="button" onClick={() => stepQty(1)} aria-label="Increase quantity">+</button>
                  </div>
                </div>
              )}

              <div className="ex-field">
                <div className="ex-amt-head">
                  <label htmlFor="ex-edit-amt">Amount (roopa)</label>
                  {!hideQty && editUnitRate !== null && editUnitRate > 0 && (
                    <button type="button" className="ex-rate-btn" onClick={calculateByRate}>
                      rate vechu calculate
                    </button>
                  )}
                </div>
                <input
                  id="ex-edit-amt"
                  type="number"
                  inputMode="decimal"
                  step="any"
                  min="0"
                  value={editAmount}
                  onChange={(e) => setEditAmount(e.target.value)}
                />
              </div>

              <div className="ex-row-2">
                <div className="ex-field">
                  <label htmlFor="ex-edit-date">Date</label>
                  <input
                    id="ex-edit-date"
                    type="date"
                    value={editDate}
                    onChange={(e) => setEditDate(e.target.value)}
                  />
                </div>
                <div className="ex-field">
                  <label htmlFor="ex-edit-time">Time</label>
                  <input
                    id="ex-edit-time"
                    type="time"
                    value={editTime}
                    onChange={(e) => setEditTime(e.target.value)}
                  />
                </div>
              </div>

              <div className="ex-sheet-actions">
                <button type="button" className="ex-save-btn" onClick={() => void saveEdit()} disabled={saving}>
                  Save
                </button>
                <button type="button" className="ex-cancel-btn" onClick={closeEdit} disabled={saving}>
                  Cancel
                </button>
              </div>

              <button
                type="button"
                className="ex-del-btn"
                onClick={() => setConfirmTarget(editing)}
                disabled={saving}
              >
                <Trash2 size={16} /> Delete cheyyu
              </button>
            </section>
          </div>
        );
      })()}

      {/* DELETE CONFIRM DIALOG */}
      {confirmTarget && (
        <div className="ex-scrim ex-scrim-top" onClick={() => setConfirmTarget(null)}>
          <div className="ex-confirm" role="alertdialog" aria-modal="true" onClick={(e) => e.stopPropagation()}>
            <h4>Ee entry delete cheyyano?</h4>
            <p>
              {itemDisplayName(confirmTarget)} — {isIncome(confirmTarget) ? '+' : ''}{fmtAmount(confirmTarget.amount)} roopa delete aakum.
            </p>
            <div className="ex-confirm-actions">
              <button type="button" className="ex-cancel-btn" onClick={() => setConfirmTarget(null)} disabled={saving}>
                Cancel
              </button>
              <button type="button" className="ex-confirm-del" onClick={() => void doDelete()} disabled={saving}>
                Delete
              </button>
            </div>
          </div>
        </div>
      )}
      {/* ACCOUNT BALANCE EDIT SHEET */}
      {editAcctOpen && (
        <div className="ex-scrim" onClick={() => setEditAcctOpen(false)}>
          <section
            className="ex-sheet"
            role="dialog"
            aria-modal="true"
            aria-label="Edit account balance"
            onClick={(e) => e.stopPropagation()}
          >
            <header className="ex-sheet-head">
              <h3>Account balance</h3>
              <button type="button" className="ex-ico" onClick={() => setEditAcctOpen(false)} aria-label="Close balance sheet">
                <X size={20} />
              </button>
            </header>

            <div className="ex-field">
              <label htmlFor="ex-acct-amt">Current balance (roopa)</label>
              <input
                id="ex-acct-amt"
                type="number"
                inputMode="decimal"
                step="any"
                min="0"
                autoFocus
                placeholder="e.g. 132"
                value={editAcctAmt}
                onChange={(e) => setEditAcctAmt(e.target.value)}
              />
            </div>

            <div className="ex-sheet-actions">
              <button type="button" className="ex-save-btn" onClick={() => void saveAcctEdit()} disabled={savingAcct}>
                Save
              </button>
              <button type="button" className="ex-cancel-btn" onClick={() => setEditAcctOpen(false)} disabled={savingAcct}>
                Cancel
              </button>
            </div>
          </section>
        </div>
      )}

      {/* KADAM ADD / EDIT / SETTLE SHEET */}
      {debtSheetMode && (
        <div className="ex-scrim" onClick={closeDebtSheet}>
          <section
            className="ex-sheet"
            role="dialog"
            aria-modal="true"
            aria-label={debtSheetMode === 'add' ? 'Add kadam' : 'Edit kadam'}
            onClick={(e) => e.stopPropagation()}
          >
            <header className="ex-sheet-head">
              <h3>{debtSheetMode === 'add' ? 'Add kadam' : 'Edit kadam'}</h3>
              <button type="button" className="ex-ico" onClick={closeDebtSheet} aria-label="Close kadam sheet">
                <X size={20} />
              </button>
            </header>

            <div className="ex-field">
              <label htmlFor="ex-debt-person">Person</label>
              <input
                id="ex-debt-person"
                type="text"
                placeholder="e.g. Rahul"
                value={debtPerson}
                onChange={(e) => setDebtPerson(e.target.value)}
              />
            </div>

            <div className="ex-field">
              <label>Direction</label>
              <div className="ex-debt-dir-row">
                <button
                  type="button"
                  className={`ex-debt-dir-btn${debtDir === 'kodukkanund' ? ' active out' : ''}`}
                  onClick={() => setDebtDir('kodukkanund')}
                >
                  ↗ Kodukkanund
                </button>
                <button
                  type="button"
                  className={`ex-debt-dir-btn${debtDir === 'tharanund' ? ' active in' : ''}`}
                  onClick={() => setDebtDir('tharanund')}
                >
                  ↙ Tharanund
                </button>
              </div>
            </div>

            <div className={debtSheetMode === 'edit' ? 'ex-row-2' : 'ex-field'}>
              <div className="ex-field">
                <label htmlFor="ex-debt-amt">Amount (roopa)</label>
                <input
                  id="ex-debt-amt"
                  type="number"
                  inputMode="decimal"
                  step="any"
                  min="0"
                  placeholder="e.g. 200"
                  value={debtAmt}
                  onChange={(e) => setDebtAmt(e.target.value)}
                />
              </div>
              {debtSheetMode === 'edit' && (
                <div className="ex-field">
                  <label htmlFor="ex-debt-rem">Remaining (baakki)</label>
                  <input
                    id="ex-debt-rem"
                    type="number"
                    inputMode="decimal"
                    step="any"
                    min="0"
                    value={debtRem}
                    onChange={(e) => setDebtRem(e.target.value)}
                  />
                </div>
              )}
            </div>

            <div className="ex-field">
              <label htmlFor="ex-debt-note">Note (optional)</label>
              <input
                id="ex-debt-note"
                type="text"
                placeholder="e.g. tea money"
                value={debtNote}
                onChange={(e) => setDebtNote(e.target.value)}
              />
            </div>

            {debtSheetMode === 'edit' && editingDebt && !editingDebt.settled && (
              <button
                type="button"
                className="ex-kadam-settle-btn"
                onClick={() => void doSettleDebt(editingDebt)}
                disabled={savingDebt}
              >
                Settle full (₹{fmtAmount(editingDebt.remaining)})
              </button>
            )}
            {debtSheetMode === 'edit' && editingDebt && editingDebt.settled && (
              <button
                type="button"
                className="ex-kadam-reopen-btn"
                onClick={() => void doReopenDebt(editingDebt)}
                disabled={savingDebt}
              >
                Reopen kadam
              </button>
            )}

            <div className="ex-sheet-actions">
              <button type="button" className="ex-save-btn" onClick={() => void saveDebtSheet()} disabled={savingDebt}>
                Save
              </button>
              <button type="button" className="ex-cancel-btn" onClick={closeDebtSheet} disabled={savingDebt}>
                Cancel
              </button>
            </div>

            {debtSheetMode === 'edit' && editingDebt && (
              <button
                type="button"
                className="ex-del-btn"
                onClick={() => setConfirmDebtDelete(editingDebt)}
                disabled={savingDebt}
              >
                <Trash2 size={16} /> Delete cheyyu
              </button>
            )}
          </section>
        </div>
      )}

      {/* KADAM DELETE CONFIRM DIALOG */}
      {confirmDebtDelete && (
        <div className="ex-scrim ex-scrim-top" onClick={() => setConfirmDebtDelete(null)}>
          <div className="ex-confirm" role="alertdialog" aria-modal="true" onClick={(e) => e.stopPropagation()}>
            <h4>Ee kadam delete cheyyano?</h4>
            <p>
              {confirmDebtDelete.person} — ₹{fmtAmount(confirmDebtDelete.amount)} ({confirmDebtDelete.direction}) delete aakum.
            </p>
            <div className="ex-confirm-actions">
              <button type="button" className="ex-cancel-btn" onClick={() => setConfirmDebtDelete(null)} disabled={savingDebt}>
                Cancel
              </button>
              <button type="button" className="ex-confirm-del" onClick={() => void doDeleteDebt()} disabled={savingDebt}>
                Delete
              </button>
            </div>
          </div>
        </div>
      )}
    </>
  );
}

const EXP_CSS = `
.ex-page{position:absolute;inset:0;z-index:2;display:flex;flex-direction:column;background:#0d0404;color:var(--text);font-family:"Geist Variable",Roboto,system-ui,sans-serif;padding:max(env(safe-area-inset-top),32px) 0 calc(66px + max(env(safe-area-inset-bottom),12px))}
.ex-head{display:flex;align-items:center;justify-content:space-between;padding:4px 16px 8px 20px}
.ex-head h2{margin:0;font:400 28px/1.1 "Geist Variable",sans-serif;letter-spacing:-.02em;color:var(--text)}
.ex-ico{flex:none;display:grid;place-items:center;width:44px;height:44px;padding:0;border:0;border-radius:50%;background:rgba(255,255,255,.07);color:var(--text)}
.ex-spin{animation:ex-rot .8s linear infinite}
@keyframes ex-rot{to{transform:rotate(360deg)}}
.ex-seg{display:flex;gap:4px;margin:0 16px 10px;padding:4px;border-radius:26px;background:rgba(255,255,255,.07);border:1px solid var(--edge)}
.ex-seg button{flex:1;height:42px;border:0;border-radius:22px;background:none;color:var(--muted);font:500 14px "Geist Variable",sans-serif;transition:background .2s,color .2s}
.ex-seg button[aria-selected=true]{background:var(--text);color:#1a0505}
.ex-period{display:flex;align-items:center;justify-content:space-between;margin:0 16px 12px;gap:8px}
.ex-arrow{display:grid;place-items:center;width:42px;height:42px;border:1px solid var(--edge);border-radius:50%;background:var(--glass);color:var(--text)}
.ex-arrow:disabled{opacity:.3}
.ex-period-label{font:500 16px/1.2 "Geist Variable",sans-serif;color:var(--text);text-align:center}
.ex-scroll{flex:1;min-height:0;overflow-y:auto;padding:0 16px 20px;display:flex;flex-direction:column;gap:12px}
.ex-summary{padding:18px 18px 16px;border-radius:22px;background:linear-gradient(155deg,color-mix(in srgb,var(--acc) 22%,#1a0909),rgba(24,9,9,.9));border:1px solid color-mix(in srgb,var(--acc) 35%,var(--edge))}
.ex-total-lbl{font-size:12px;color:var(--muted);letter-spacing:.04em;text-transform:uppercase}
.ex-total-big{margin-top:4px;font:600 38px/1.05 "Geist Variable",sans-serif;font-variant-numeric:tabular-nums;color:var(--text)}
.ex-summary-meta{display:flex;flex-wrap:wrap;gap:12px;margin-top:10px;font-size:13px;color:var(--muted);font-variant-numeric:tabular-nums}
.ex-top-day{margin-top:10px;padding:8px 12px;border-radius:12px;background:rgba(255,255,255,.07);font-size:13px;color:var(--warm);font-variant-numeric:tabular-nums}
.ex-loading,.ex-error{text-align:center;font-size:14px;color:var(--muted);padding:16px}
.ex-error{color:#ff8f8f}
.ex-empty{display:flex;flex-direction:column;align-items:center;gap:14px;padding:36px 18px;border-radius:22px;background:var(--glass);border:1px solid var(--edge);text-align:center}
.ex-empty p{margin:0;font-size:15px;color:var(--muted)}
.ex-cta{height:46px;padding:0 22px;border:0;border-radius:23px;background:var(--text);color:#1a0505;font:600 14px "Geist Variable",sans-serif}
.ex-card{padding:14px 14px;border-radius:20px;background:var(--glass);border:1px solid var(--edge)}
.ex-sec-head{display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:10px}
.ex-sec-head h3{margin:0;font:500 14px/1 "Geist Variable",sans-serif;color:var(--text)}
.ex-sec-head span{font-size:12px;color:var(--muted);font-variant-numeric:tabular-nums}
.ex-date-hdr{font:500 13px/1 "Geist Variable",sans-serif;color:var(--muted);padding:0 4px 10px;border-bottom:1px solid var(--edge);margin-bottom:6px}
.ex-entries{display:flex;flex-direction:column}
.ex-entry-row{display:grid;grid-template-columns:64px minmax(0,1fr) auto auto;align-items:center;gap:8px;width:100%;padding:12px 6px;border:0;border-bottom:1px solid rgba(255,255,255,.06);background:none;color:var(--text);text-align:left;font-variant-numeric:tabular-nums}
.ex-entry-row:last-child{border-bottom:0}
.ex-e-time{font-size:11px;color:var(--muted);white-space:nowrap}
.ex-e-item{font-size:14px;font-weight:500;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.ex-e-qty{font-size:12px;color:var(--muted);white-space:nowrap}
.ex-e-amt{font-size:14px;font-weight:600;color:var(--warm);white-space:nowrap;text-align:right}
.ex-bd-list{display:flex;flex-direction:column;gap:12px}
.ex-bd-row{display:flex;flex-direction:column;gap:5px}
.ex-bd-top{display:flex;justify-content:space-between;align-items:baseline;gap:8px}
.ex-bd-name{display:flex;align-items:baseline;gap:8px;min-width:0}
.ex-bd-name b{font-size:14px;font-weight:500;color:var(--text);overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.ex-bd-name small{font-size:12px;color:var(--muted);white-space:nowrap;font-variant-numeric:tabular-nums}
.ex-bd-amt{display:flex;align-items:baseline;gap:6px;white-space:nowrap;font-variant-numeric:tabular-nums}
.ex-bd-amt b{font-size:14px;font-weight:600;color:var(--text)}
.ex-bd-amt small{font-size:11px;color:var(--muted)}
.ex-bar-track{height:6px;border-radius:3px;background:rgba(255,255,255,.09);overflow:hidden}
.ex-bar-fill{height:100%;border-radius:3px;background:linear-gradient(90deg,var(--acc),var(--warm))}
.ex-w-chart{display:grid;grid-template-columns:repeat(7,1fr);gap:6px;height:148px;align-items:end;padding-top:6px}
.ex-w-col{display:flex;flex-direction:column;align-items:center;gap:5px;height:100%;padding:0;border:0;background:none;color:var(--muted)}
.ex-w-val{height:14px;font-size:10px;font-weight:500;color:var(--text);font-variant-numeric:tabular-nums;white-space:nowrap}
.ex-w-col.today .ex-w-val,.ex-w-col.active .ex-w-val{color:var(--warm);font-weight:600}
.ex-w-track{flex:1;width:100%;max-width:26px;display:flex;align-items:flex-end;background:transparent}
.ex-w-bar{width:100%;border-radius:8px 8px 0 0;background:rgba(255,255,255,.34);transition:height .25s ease}
.ex-w-col.zero .ex-w-bar{border-radius:2px;background:rgba(255,255,255,.16)}
.ex-w-col.today:not(.zero) .ex-w-bar,.ex-w-col.active:not(.zero) .ex-w-bar{background:linear-gradient(180deg,var(--warm),var(--acc))}
.ex-w-col.today.zero .ex-w-bar{background:var(--warm);opacity:.7}
.ex-w-col.today .ex-w-lbl,.ex-w-col.active .ex-w-lbl{color:var(--text);font-weight:600}
.ex-w-lbl{font-size:11px}
.ex-m-chart{display:flex;align-items:flex-end;gap:2px;height:124px;padding-top:4px}
.ex-m-col{flex:1;min-width:0;display:flex;flex-direction:column;align-items:center;gap:4px;height:100%;padding:0;border:0;background:none}
.ex-m-val{height:13px;font-size:9px;color:var(--warm);font-variant-numeric:tabular-nums;white-space:nowrap}
.ex-m-track{flex:1;width:100%;display:flex;align-items:flex-end;background:transparent}
.ex-m-bar{width:100%;border-radius:3px 3px 0 0;background:rgba(255,255,255,.34)}
.ex-m-col.zero .ex-m-bar{border-radius:1px;background:rgba(255,255,255,.16)}
.ex-m-col.today:not(.zero) .ex-m-bar,.ex-m-col.active:not(.zero) .ex-m-bar{background:linear-gradient(180deg,var(--warm),var(--acc))}
.ex-m-col.today.zero .ex-m-bar{background:var(--warm);opacity:.7}
.ex-m-lbl{height:12px;font-size:9px;color:var(--muted);font-variant-numeric:tabular-nums}
.ex-day-list{display:flex;flex-direction:column}
.ex-day-row{display:flex;justify-content:space-between;align-items:center;width:100%;padding:12px 6px;border:0;border-bottom:1px solid rgba(255,255,255,.06);background:none;color:var(--text);font-variant-numeric:tabular-nums}
.ex-day-row:last-child{border-bottom:0}
.ex-day-row.today .ex-d-left b{color:var(--warm)}
.ex-d-left{display:flex;align-items:baseline;gap:8px}
.ex-d-left b{font-size:14px;font-weight:500}
.ex-d-left small{font-size:12px;color:var(--muted)}
.ex-d-right{display:flex;align-items:center;gap:4px;color:var(--muted)}
.ex-d-right b{font-size:14px;font-weight:600;color:var(--text)}
.ex-toast{position:fixed;left:50%;bottom:calc(82px + max(env(safe-area-inset-bottom),12px));transform:translateX(-50%);z-index:40;padding:10px 18px;border-radius:999px;background:var(--text);color:#1a0505;font:600 13px "Geist Variable",sans-serif;box-shadow:0 8px 28px rgba(0,0,0,.6)}
.ex-scrim{position:fixed;inset:0;z-index:30;background:rgba(0,0,0,.65);display:flex;align-items:flex-end;justify-content:center}
.ex-scrim-top{z-index:35;align-items:center;padding:20px}
.ex-sheet{width:100%;max-width:480px;max-height:92dvh;overflow-y:auto;border-radius:28px 28px 0 0;background:#170808;border-top:1px solid var(--edge);padding:14px 18px max(env(safe-area-inset-bottom),20px);display:flex;flex-direction:column;gap:10px}
.ex-sheet-head{display:flex;align-items:center;justify-content:space-between}
.ex-sheet-head h3{margin:0;font:500 19px/1.1 "Geist Variable",sans-serif;color:var(--text)}
.ex-field{display:flex;flex-direction:column;gap:5px}
.ex-field label{font-size:12px;color:var(--muted)}
.ex-field input{height:44px;padding:0 12px;border:1px solid var(--edge);border-radius:12px;background:#220e0e;color:var(--text);font:400 15px "Geist Variable",sans-serif;font-variant-numeric:tabular-nums}
.ex-stepper{display:flex;align-items:center;justify-content:space-between;height:44px;padding:0 6px;border:1px solid var(--edge);border-radius:12px;background:#220e0e}
.ex-stepper button{width:38px;height:32px;border:0;border-radius:9px;background:rgba(255,255,255,.1);color:var(--text);font-size:20px;line-height:1}
.ex-stepper span{font:600 17px "Geist Variable",sans-serif;font-variant-numeric:tabular-nums}
.ex-amt-head{display:flex;align-items:center;justify-content:space-between;gap:8px}
.ex-rate-btn{padding:4px 10px;border:1px solid color-mix(in srgb,var(--acc) 55%,var(--edge));border-radius:999px;background:color-mix(in srgb,var(--acc) 18%,transparent);color:var(--warm);font:500 12px "Geist Variable",sans-serif}
.ex-row-2{display:grid;grid-template-columns:1fr 1fr;gap:10px}
.ex-sheet-actions{display:grid;grid-template-columns:1fr 1fr;gap:10px;margin-top:2px}
.ex-save-btn{height:46px;border:0;border-radius:23px;background:var(--text);color:#1a0505;font:600 15px "Geist Variable",sans-serif}
.ex-cancel-btn{height:46px;border:1px solid var(--edge);border-radius:23px;background:rgba(255,255,255,.06);color:var(--text);font:500 15px "Geist Variable",sans-serif}
.ex-del-btn{display:inline-flex;align-items:center;justify-content:center;gap:6px;width:100%;height:46px;flex:none;border:1.5px solid #ff5a5a;border-radius:23px;background:transparent;color:#ff6b6b;font:600 14px "Geist Variable",sans-serif;cursor:pointer}
.ex-del-btn:active{background:rgba(229,57,53,.14)}
.ex-swipe-wrap{position:relative;overflow:hidden;border-bottom:1px solid rgba(255,255,255,.06);border-radius:10px}
.ex-swipe-wrap:last-child{border-bottom:0}
.ex-swipe-del{position:absolute;top:0;right:0;bottom:0;width:88px;border:0;background:#e53935;color:#fff;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:2px;font:600 12px "Geist Variable",sans-serif;cursor:pointer}
.ex-swipe-fg{position:relative;z-index:1;background:#1a0909;transition:transform .2s ease;border-bottom:0!important;touch-action:pan-y}
.ex-swipe-fg.dragging{transition:none}
.ex-confirm{width:100%;max-width:340px;border-radius:22px;background:#1d0b0b;border:1px solid var(--edge);padding:20px;display:flex;flex-direction:column;gap:12px}
.ex-confirm h4{margin:0;font:600 18px/1.2 "Geist Variable",sans-serif;color:var(--text)}
.ex-confirm p{margin:0;font-size:14px;color:var(--muted)}
.ex-confirm-actions{display:grid;grid-template-columns:1fr 1fr;gap:10px;margin-top:4px}
.ex-confirm-del{height:48px;border:0;border-radius:24px;background:#e53935;color:#fff;font:600 15px "Geist Variable",sans-serif}
.ex-tri{display:grid;grid-template-columns:repeat(3,1fr);gap:8px}
.ex-tri-col{display:flex;flex-direction:column;gap:4px;min-width:0}
.ex-tri-val{font:600 20px/1.1 "Geist Variable",sans-serif;font-variant-numeric:tabular-nums;color:var(--text);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.ex-inc-txt{color:#4ade80!important}
.ex-bal-neg{color:#ff6b6b!important}
.ex-target{margin-top:12px;display:flex;flex-direction:column;gap:5px}
.ex-target-head{display:flex;justify-content:space-between;align-items:baseline;font-size:12px;color:var(--muted);font-variant-numeric:tabular-nums}
.ex-target-head b{color:#4ade80;font-weight:600}
.ex-target-track{height:7px;border-radius:4px;background:rgba(255,255,255,.1);overflow:hidden}
.ex-target-fill{height:100%;border-radius:4px;background:linear-gradient(90deg,#22c55e,#4ade80);transition:width .25s ease}
.ex-wm-top{display:flex;justify-content:space-between;align-items:flex-end;gap:10px;flex-wrap:wrap}
.ex-wm-net{display:flex;flex-direction:column;align-items:flex-end;gap:2px;font-size:13px;font-weight:600;font-variant-numeric:tabular-nums}
.ex-entry-row.income .ex-e-item{color:#86efac}
.ex-inc-dot{display:inline-block;width:6px;height:6px;border-radius:50%;background:#4ade80;margin-right:2px;vertical-align:middle}
.ex-inc-dot.sm{width:4px;height:4px;margin-right:0}
.ex-acct-row{display:flex;align-items:center;justify-content:space-between;gap:8px;width:100%;padding:10px 14px;border:1px solid var(--edge);border-radius:14px;background:rgba(255,255,255,.04);color:var(--text);font:500 13px/1.2 "Geist Variable",sans-serif;font-variant-numeric:tabular-nums;cursor:pointer;text-align:left}
.ex-acct-row:active{background:rgba(255,255,255,.09)}
.ex-acct-left{color:var(--muted);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.ex-acct-chev{color:var(--muted);opacity:.7;flex:none}
.ex-kadam-card{padding:14px}
.ex-kadam-head{margin-bottom:8px;flex-wrap:wrap}
.ex-kadam-title{display:flex;align-items:center;gap:8px;min-width:0}
.ex-kadam-net{font-size:11px;font-weight:600;padding:2px 8px;border-radius:999px;font-variant-numeric:tabular-nums;white-space:nowrap}
.ex-kadam-net.pos{background:rgba(74,222,128,.14);color:#4ade80}
.ex-kadam-net.neg{background:rgba(255,107,107,.14);color:#ff6b6b}
.ex-kadam-head-btns{display:flex;align-items:center;gap:6px}
.ex-kadam-toggle{padding:4px 9px;border:1px solid var(--edge);border-radius:999px;background:rgba(255,255,255,.05);color:var(--muted);font:500 11px "Geist Variable",sans-serif;cursor:pointer;white-space:nowrap}
.ex-kadam-add-btn{padding:4px 10px;border:1px solid color-mix(in srgb,var(--acc) 55%,var(--edge));border-radius:999px;background:color-mix(in srgb,var(--acc) 18%,transparent);color:var(--warm);font:600 11px "Geist Variable",sans-serif;cursor:pointer;white-space:nowrap}
.ex-kadam-totals{display:flex;flex-wrap:wrap;gap:12px;margin-bottom:8px;font-size:12px;font-variant-numeric:tabular-nums}
.ex-kadam-tot-out{color:#ff8a8a}
.ex-kadam-tot-in{color:#4ade80}
.ex-kadam-empty{font-size:13px;color:var(--muted);padding:6px 2px}
.ex-kadam-list{display:flex;flex-direction:column}
.ex-kadam-row{display:flex;align-items:center;gap:10px;width:100%;padding:10px 4px;border:0;border-bottom:1px solid rgba(255,255,255,.06);background:none;color:var(--text);text-align:left;cursor:pointer;font-variant-numeric:tabular-nums}
.ex-kadam-row:last-child{border-bottom:0}
.ex-kadam-row.settled{opacity:.52}
.ex-kadam-row.settled .ex-kadam-info b{text-decoration:line-through;color:var(--muted)}
.ex-kadam-arrow{flex:none;display:grid;place-items:center;width:28px;height:28px;border-radius:50%;font-size:14px;font-weight:700;line-height:1}
.ex-kadam-arrow.out{background:rgba(255,107,107,.16);color:#ff6b6b}
.ex-kadam-arrow.in{background:rgba(74,222,128,.16);color:#4ade80}
.ex-kadam-arrow.done{background:rgba(255,255,255,.08);color:var(--muted)}
.ex-kadam-info{flex:1;min-width:0;display:flex;flex-direction:column;gap:2px}
.ex-kadam-info b{font-size:14px;font-weight:500;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.ex-kadam-info small{font-size:11px;color:var(--muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.ex-kadam-amt{display:flex;flex-direction:column;align-items:flex-end;gap:1px;white-space:nowrap}
.ex-kadam-amt b{font-size:14px;font-weight:600}
.ex-kadam-amt small{font-size:10px;color:var(--muted)}
.ex-kadam-amt.out b{color:#ff8a8a}
.ex-kadam-amt.in b{color:#4ade80}
.ex-kadam-amt.done b{color:var(--muted)}
.ex-debt-dir-row{display:grid;grid-template-columns:1fr 1fr;gap:8px}
.ex-debt-dir-btn{height:42px;border:1px solid var(--edge);border-radius:12px;background:#220e0e;color:var(--muted);font:500 13px "Geist Variable",sans-serif;cursor:pointer}
.ex-debt-dir-btn.active.out{border-color:#ff6b6b;background:rgba(255,107,107,.14);color:#ff8a8a;font-weight:600}
.ex-debt-dir-btn.active.in{border-color:#4ade80;background:rgba(74,222,128,.14);color:#4ade80;font-weight:600}
.ex-kadam-settle-btn{width:100%;height:46px;flex:none;border:0;border-radius:23px;background:#22c55e;color:#052e16;font:600 14px "Geist Variable",sans-serif;cursor:pointer}
.ex-kadam-reopen-btn{width:100%;height:44px;flex:none;border:1px solid var(--edge);border-radius:22px;background:rgba(255,255,255,.07);color:var(--text);font:500 14px "Geist Variable",sans-serif;cursor:pointer}
`;
