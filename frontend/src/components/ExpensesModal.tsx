import { useEffect, useState, type CSSProperties } from 'react';
import {
  addExpense,
  clearExpenses,
  deleteExpense,
  listExpenses,
  updateExpense,
  type ExpenseItem,
  type ExpenseSummary,
} from '../lib/phone';

const CATEGORIES = ['fuel', 'food', 'travel', 'bills', 'shopping', 'other'];

type Props = { onClose: () => void };

export function ExpensesModal({ onClose }: Props) {
  const [month, setMonth] = useState(() => new Date().toISOString().slice(0, 7));
  const [summary, setSummary] = useState<ExpenseSummary | null>(null);
  const [amount, setAmount] = useState('');
  const [category, setCategory] = useState('fuel');
  const [note, setNote] = useState('');
  const [date, setDate] = useState(() => new Date().toISOString().slice(0, 10));
  const [editingId, setEditingId] = useState<string | null>(null);
  const [viewTab, setViewTab] = useState<'daily' | 'monthly'>('daily');
  const [msg, setMsg] = useState('');
  const [confirmClear, setConfirmClear] = useState(false);

  const load = async (m = month) => {
    try {
      setSummary(await listExpenses(m));
    } catch (e) {
      setMsg(e instanceof Error ? e.message : String(e));
    }
  };

  useEffect(() => {
    void load(month);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [month]);

  const submit = async () => {
    const val = Number(amount);
    if (!Number.isFinite(val) || val <= 0) {
      setMsg('Enter a valid amount.');
      return;
    }
    setMsg('');
    if (editingId) {
      await updateExpense(editingId, val, category, note || category, date);
      setEditingId(null);
      setMsg('Expense updated.');
    } else {
      await addExpense(val, category, note || category, date);
      setMsg('Expense saved.');
    }
    setAmount('');
    setNote('');
    await load(month);
  };

  const startEdit = (it: ExpenseItem) => {
    setEditingId(it.id);
    setAmount(String(it.amount));
    setCategory(it.category);
    setNote(it.note);
    setDate(it.date);
  };

  const remove = async (id: string) => {
    await deleteExpense(id);
    if (editingId === id) setEditingId(null);
    await load(month);
  };

  const handleClearDb = async () => {
    if (!confirmClear) {
      setConfirmClear(true);
      setMsg('Tap "Confirm Clear" to wipe all saved expenses.');
      return;
    }
    try {
      const res = await clearExpenses();
      setConfirmClear(false);
      setEditingId(null);
      setMsg(`Expense DB cleared (${res.deleted} deleted).`);
      await load(month);
    } catch (e) {
      setMsg(e instanceof Error ? e.message : String(e));
    }
  };

  // Group entries by date (newest day first) with daily total.
  const groupedDays: Array<{ date: string; total: number; items: ExpenseItem[] }> = [];
  const dayMap = new Map<string, ExpenseItem[]>();
  for (const it of summary?.items ?? []) {
    const list = dayMap.get(it.date) ?? [];
    list.push(it);
    dayMap.set(it.date, list);
  }
  Array.from(dayMap.entries())
    .sort((a, b) => b[0].localeCompare(a[0]))
    .forEach(([d, list]) => {
      const total = Math.round(list.reduce((s, x) => s + x.amount, 0) * 100) / 100;
      groupedDays.push({ date: d, total, items: list });
    });

  return (
    <div style={backdrop} role="dialog" aria-modal="true" aria-label="Expenses">
      <div style={card}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 6 }}>
          <strong style={{ fontSize: 16 }}>Expenses ({summary?.month ?? month})</strong>
          <div style={{ display: 'flex', gap: 6 }}>
            <button
              type="button"
              onClick={() => void handleClearDb()}
              style={{ ...pillBtn, color: '#ff9b9b', borderColor: 'rgba(255,100,100,0.4)' }}
            >
              {confirmClear ? 'Confirm Clear' : 'Clear DB'}
            </button>
            <button type="button" onClick={onClose} style={pillBtn}>Close</button>
          </div>
        </div>

        <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 8 }}>
          <div style={statCard}>
            <div style={{ fontSize: 11, opacity: 0.72 }}>ഇന്ന് (TODAY)</div>
            <div style={{ fontSize: 22, fontWeight: 700, color: '#ffd1b8' }}>₹{summary?.todayTotal ?? 0}</div>
          </div>
          <div style={statCard}>
            <div style={{ fontSize: 11, opacity: 0.72 }}>ഈ മാസം (THIS MONTH)</div>
            <div style={{ fontSize: 22, fontWeight: 700, color: '#ff9a80' }}>₹{summary?.total ?? 0}</div>
          </div>
        </div>

        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
          <input
            type="month"
            value={month}
            onChange={(e) => setMonth(e.target.value)}
            style={inputStyle}
          />
          <div style={{ display: 'flex', gap: 4 }}>
            {(['daily', 'monthly'] as const).map((t) => (
              <button
                key={t}
                type="button"
                onClick={() => setViewTab(t)}
                style={viewTab === t ? activeTabBtn : pillBtn}
              >
                {t === 'daily' ? 'By Day' : 'All'}
              </button>
            ))}
          </div>
        </div>

        <div style={panel}>
          <div style={{ display: 'flex', gap: 6 }}>
            <input
              type="number"
              placeholder="Amount ₹"
              value={amount}
              onChange={(e) => setAmount(e.target.value)}
              style={{ ...inputStyle, width: 96 }}
            />
            <select value={category} onChange={(e) => setCategory(e.target.value)} style={{ ...inputStyle, flex: 1 }}>
              {CATEGORIES.map((c) => (
                <option key={c} value={c}>{c}</option>
              ))}
            </select>
          </div>
          <div style={{ display: 'flex', gap: 6 }}>
            <input
              placeholder="Item (e.g. ചായ / Petrol)"
              value={note}
              onChange={(e) => setNote(e.target.value)}
              style={{ ...inputStyle, flex: 1 }}
            />
            <input type="date" value={date} onChange={(e) => setDate(e.target.value)} style={{ ...inputStyle, width: 126 }} />
          </div>
          <div style={{ display: 'flex', gap: 6 }}>
            <button type="button" onClick={() => void submit()} style={primaryBtn}>
              {editingId ? 'Save edit' : 'Add expense'}
            </button>
            {editingId && (
              <button type="button" onClick={() => (setEditingId(null), setAmount(''), setNote(''))} style={pillBtn}>
                Cancel
              </button>
            )}
          </div>
          {msg && <span style={{ fontSize: 11, color: '#9ef0b0' }}>{msg}</span>}
        </div>

        <div style={{ maxHeight: 280, overflowY: 'auto', display: 'flex', flexDirection: 'column', gap: 8 }}>
          {viewTab === 'daily' ? (
            groupedDays.map((g) => (
              <div key={g.date} style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', fontSize: 12, padding: '2px 4px', borderBottom: '1px solid rgba(255,255,255,0.1)' }}>
                  <b>{g.date}</b>
                  <b style={{ color: '#ffbe8a' }}>ആകെ: ₹{g.total}</b>
                </div>
                {g.items.map((it) => (
                  <div key={it.id} style={row}>
                    <div style={{ flex: 1, minWidth: 0 }}>
                      <div style={{ fontSize: 13 }}>
                        <b>₹{it.amount}</b> · {it.note || it.category}
                      </div>
                      <div style={{ fontSize: 10, opacity: 0.68 }}>
                        {new Date(it.ts).toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' })} · {it.category}
                      </div>
                    </div>
                    <button type="button" onClick={() => startEdit(it)} style={miniBtn}>Edit</button>
                    <button type="button" onClick={() => void remove(it.id)} style={{ ...miniBtn, color: '#ff9b9b' }}>Del</button>
                  </div>
                ))}
              </div>
            ))
          ) : (
            (summary?.items ?? []).map((it) => (
              <div key={it.id} style={row}>
                <div style={{ flex: 1, minWidth: 0 }}>
                  <div style={{ fontSize: 13 }}>
                    <b>₹{it.amount}</b> · {it.note || it.category}
                  </div>
                  <div style={{ fontSize: 10, opacity: 0.68 }}>
                    {it.date} · {it.category}
                  </div>
                </div>
                <button type="button" onClick={() => startEdit(it)} style={miniBtn}>Edit</button>
                <button type="button" onClick={() => void remove(it.id)} style={{ ...miniBtn, color: '#ff9b9b' }}>Del</button>
              </div>
            ))
          )}
          {summary && summary.items.length === 0 && (
            <p style={{ margin: 0, fontSize: 12, opacity: 0.65 }}>No expenses in {month}. Try saying “ചായ 20 രൂപ” or “petrolinu 200”.</p>
          )}
        </div>
      </div>
    </div>
  );
}

const backdrop: CSSProperties = {
  position: 'fixed',
  inset: 0,
  zIndex: 1200,
  background: 'rgba(10, 8, 12, 0.92)',
  display: 'flex',
  alignItems: 'center',
  justifyContent: 'center',
  padding: 16,
  backdropFilter: 'blur(10px)',
};
const card: CSSProperties = {
  width: '100%',
  maxWidth: 420,
  borderRadius: 18,
  border: '1px solid rgba(255,255,255,0.14)',
  background: 'rgba(22, 18, 24, 0.98)',
  color: '#f5ecea',
  padding: 18,
  display: 'flex',
  flexDirection: 'column',
  gap: 10,
};
const panel: CSSProperties = {
  borderRadius: 12,
  border: '1px solid rgba(255,255,255,0.1)',
  background: 'rgba(0,0,0,0.28)',
  padding: 10,
  display: 'flex',
  flexDirection: 'column',
  gap: 6,
};
const row: CSSProperties = {
  display: 'flex',
  alignItems: 'center',
  gap: 6,
  padding: '6px 10px',
  borderRadius: 10,
  background: 'rgba(255,255,255,0.04)',
};
const inputStyle: CSSProperties = {
  padding: '6px 8px',
  borderRadius: 8,
  border: '1px solid rgba(255,255,255,0.16)',
  background: 'rgba(0,0,0,0.35)',
  color: '#fff',
  fontSize: 12,
};
const pillBtn: CSSProperties = {
  padding: '5px 10px',
  borderRadius: 999,
  border: '1px solid rgba(255,255,255,0.2)',
  background: 'transparent',
  color: '#f5ecea',
  fontSize: 12,
  cursor: 'pointer',
};
const primaryBtn: CSSProperties = {
  padding: '6px 12px',
  borderRadius: 999,
  border: '1px solid rgba(255,110,110,0.6)',
  background: 'rgba(220,70,70,0.28)',
  color: '#fff',
  fontSize: 12,
  fontWeight: 600,
  cursor: 'pointer',
};
const miniBtn: CSSProperties = {
  padding: '3px 8px',
  borderRadius: 6,
  border: '1px solid rgba(255,255,255,0.18)',
  background: 'transparent',
  color: '#f5ecea',
  fontSize: 11,
  cursor: 'pointer',
};
const statCard: CSSProperties = {
  borderRadius: 12,
  border: '1px solid rgba(255,255,255,0.12)',
  background: 'rgba(255,140,110,0.08)',
  padding: '8px 10px',
  textAlign: 'center',
};
const activeTabBtn: CSSProperties = {
  ...pillBtn,
  borderColor: 'rgba(255,138,112,0.75)',
  background: 'rgba(255,138,112,0.22)',
  color: '#fff',
  fontWeight: 600,
};
