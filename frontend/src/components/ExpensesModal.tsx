import { useEffect, useState, type CSSProperties } from 'react';
import {
  addExpense,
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
  const [viewTab, setViewTab] = useState<'category' | 'daily' | 'monthly'>('category');
  const [msg, setMsg] = useState('');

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

  const maxCat = Math.max(1, ...(summary?.categories.map((c) => c.total) ?? [1]));
  const dailyTotals = summary?.dailyTotals ?? [];
  const maxDay = Math.max(1, ...dailyTotals.map((d) => d.total));

  return (
    <div style={backdrop} role="dialog" aria-modal="true" aria-label="Expenses">
      <div style={card}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <strong style={{ fontSize: 16 }}>Expenses ({summary?.month ?? month})</strong>
          <button type="button" onClick={onClose} style={pillBtn}>Close</button>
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
            {(['category', 'daily', 'monthly'] as const).map((t) => (
              <button
                key={t}
                type="button"
                onClick={() => setViewTab(t)}
                style={viewTab === t ? activeTabBtn : pillBtn}
              >
                {t === 'category' ? 'Category' : t === 'daily' ? 'Daily' : 'Monthly'}
              </button>
            ))}
          </div>
        </div>

        {viewTab === 'category' && summary && summary.categories.length > 0 && (
          <div style={panel}>
            {summary.categories.map((c) => (
              <div key={c.category} style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 12 }}>
                <span style={{ width: 72, textTransform: 'capitalize' }}>{c.category}</span>
                <div style={{ flex: 1, height: 6, borderRadius: 99, background: 'rgba(255,255,255,0.1)', overflow: 'hidden' }}>
                  <div style={{ width: `${Math.round((c.total / maxCat) * 100)}%`, height: '100%', background: '#ff8a70' }} />
                </div>
                <span style={{ width: 64, textAlign: 'right' }}>₹{c.total}</span>
              </div>
            ))}
          </div>
        )}

        {viewTab === 'daily' && (
          <div style={{ ...panel, maxHeight: 160, overflowY: 'auto' }}>
            {dailyTotals.length > 0 ? dailyTotals.map((d) => (
              <div key={d.date} style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 12 }}>
                <span style={{ width: 84 }}>{d.date}</span>
                <div style={{ flex: 1, height: 6, borderRadius: 99, background: 'rgba(255,255,255,0.1)', overflow: 'hidden' }}>
                  <div style={{ width: `${Math.round((d.total / maxDay) * 100)}%`, height: '100%', background: '#ffbe8a' }} />
                </div>
                <span style={{ width: 64, textAlign: 'right' }}>₹{d.total}</span>
              </div>
            )) : (
              <span style={{ fontSize: 12, opacity: 0.65 }}>No daily entries yet.</span>
            )}
          </div>
        )}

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
              placeholder="Note (e.g. Petrol)"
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

        <div style={{ maxHeight: viewTab === 'monthly' ? 280 : 180, overflowY: 'auto', display: 'flex', flexDirection: 'column', gap: 6 }}>
          {(summary?.items ?? []).map((it) => (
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
          ))}
          {summary && summary.items.length === 0 && (
            <p style={{ margin: 0, fontSize: 12, opacity: 0.65 }}>No expenses in {month}. Try saying “Petrolinu 300 poyi” or “Chaya 20”.</p>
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
