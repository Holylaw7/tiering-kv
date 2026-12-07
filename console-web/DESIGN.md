# Tiering-KV Console Design System (`DESIGN.md` — Warm Studio Enterprise · Scheme B)

> Extracted directly from the approved Google Stitch design exploration (`projects/2131328217832150316`, design system `assets/3616785512969174441`, dashboard screen `5f48d45168224b75a2325a3bae104bf7`, login screen `3865d16f7c834dec967d8c208799c23c`) and verified against all 35 WCAG 2.1 AA (`>= 4.5:1`) contrast gates in `src/styles/designTokens.test.ts` and strict CSP (`font-src 'self'`) in `nginx.conf`.

## 1. Visual Philosophy & Atmosphere
- **Aesthetic**: Contemporary warm-neutral SaaS studio workspace (inspired by Stripe & Brackenfold Studio). Calm, modern, executive, and genuinely human-crafted — eliminating both stiff 2018 ERP spreadsheet gridlines and flashy AI template clichés.
- **Spatial Depth**: Warm Alabaster canvas (`#FAF9F6`) paired with elevated pure-white Bento cards (`#FFFFFF`), generous `14px–16px` corners, whisper-soft warm borders (`rgba(28, 25, 23, 0.055)`), and subtle two-layer ambient elevation (`0 1px 2px rgba(28, 25, 23, 0.03), 0 6px 20px rgba(28, 25, 23, 0.038)`).
- **Metric Differentiation**: Operational telemetry is visually differentiated across 6 earth-jewel semantic domains (Cobalt, Forest Emerald, Warm Amber, Terracotta, Indigo, Crimson) paired with compact inline micro-visualizations (sparklines, percentile pills, watermark gauges, radial hit-rate donut rings, hot/cold stacked bars).

## 2. Color Palette & 1:1 Token Mapping (`src/styles/tokens.css`)

### Warm Stone Neutrals
| Token | Hex | Role |
| :--- | :--- | :--- |
| `--bg` | `#faf9f6` | Warm alabaster outer page canvas & login backdrop |
| `--surface` | `#ffffff` | Floating Bento cards, sidebar, dialogs, login card |
| `--surface-2` | `#f5f4f0` | Soft warm stone low container, table headers, inset strips |
| `--surface-3` | `#f0efea` | Pill-track segmented control grooves, progress tracks, muted pills |
| `--surface-hover` | `#f5f4f0` | Subtle warm hover highlight for nav & table rows |
| `--line` | `#e7e5e4` | Crisp stone hairline divider |
| `--line-soft` | `#f0efea` | Internal row dividers & chart split lines |
| `--line-strong` | `#d6d3d1` | Input borders & interactive hover outlines |
| `--text` / `--text-1` | `#1c1917` | Warm obsidian charcoal primary ink (`17.4:1` on `#fff`) |
| `--text-2` | `#57534e` | Warm slate secondary copy (`7.6:1` on `#fff`) |
| `--text-3` | `#615c56` | Muted metadata, captions, chart labels (`6.4:1` / `5.8:1` / `5.5:1` AA) |
| `--text-4` | `#a8a29e` | Placeholders & disabled iconography |

### 6-Domain Earth-Jewel Semantic Palette (35/35 WCAG 2.1 AA Verified)
| Domain | Primary / Graphic | Accessible Text | Soft Tint | Hairline | Usage |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Traffic / Primary / Cold Tier** | `--accent: #2563eb` | `#2563eb` (`5.17:1`) | `--accent-soft: #eff6ff` (`4.75:1`) | `--accent-line: #bfdbfe` | Primary CTAs, active nav pills, QPS throughput, cold SSTable |
| **Latency / Healthy / Cache Tile** | `--success: #047857` | `#047857` (`5.48:1`) | `--success-soft: #ecfdf5` (`5.14:1`) | `--success-line: #a7f3d0` | Online / READY status, P50/P95 latency pills, BlockCache tile |
| **Hot Tier / Engine Memory** | `--tier-hot: #d97706` | `--tier-hot-text: #92400e` (`7.0:1`) | `--tier-hot-soft: #fef7e6` | `--tier-hot-line: #fde68a` | MemTable hot tier, memory watermarks, write-scope caution |
| **Cache Donut / P99 Accent** | `--metric-terracotta: #c2410c` | `#c2410c` (`5.18:1`) | `--metric-terracotta-soft: #fff3eb` (`4.75:1`) | `--metric-terracotta-line: #fed7aa` | BlockCache radial donut ring, P99 latency curve |
| **Keyspace / Secondary Scale** | `--metric-indigo: #4338ca` | `#4338ca` (`7.90:1`) | `--metric-indigo-soft: #eef2ff` (`7.07:1`) | `--metric-indigo-line: #c7d2fe` | Keyspace totals, PITR recovery windows, schedules |
| **Danger / Error / Threshold** | `--danger: #be2a25` | `#be2a25` (`5.66:1`) | `--danger-soft: #fef2f2` (`5.21:1`) | `--danger-line: #fecaca` | Offline / failed states, 2.0 GiB ceiling, destructive links |

## 3. Typography Rules (0 KB Local System Stack, CSP Compliant)
- **Primary UI Font (`--font-sans`)**: Clean standard sans-serif (`'Inter', -apple-system, BlinkMacSystemFont, 'PingFang SC', 'Microsoft YaHei UI', 'Microsoft YaHei', 'Hiragino Sans GB', 'Segoe UI', 'Noto Sans SC', sans-serif`) with `font-variant-numeric: tabular-nums` globally.
- **No Coding Fonts in Standard UI**: Headings, KPI figures, IP endpoints, timestamps, chart ticks (`CHART_FONT_SANS`), and tables use standard proportional sans-serif (`tabular-nums`) — never coding monospace with slashed zeros.
- **Monospace Scope (`--font-mono`)**: Restricted exclusively to `TerminalView`, raw JSON/RESP value editors, and copyable offline PITR CLI snippets.
- **Minimum Font Floor**: Strictly `>= 12px` across all CSS and Vue components (enforced by `designTokens.test.ts`).

## 4. Component & Layout Guidelines
- **App Shell**: Seamless warm-alabaster shell with clean collapsible white left sidebar (`236px`) featuring Cobalt cube branding + soft `#EFF6FF` pill-rounded active states, and a calm `60px` integrated topbar with warm pill instance switcher, alert pill, and Cobalt avatar account menu.
- **Login Page**: Full-viewport `#FAF9F6` warm alabaster canvas with a single centered floating white Bento card (`420px`, `16px` radius), Cobalt cube brand mark, standard credential form, vibrant Cobalt primary submit button, and OIDC SSO action.
- **Bento Cards & Tables**: `14px` rounded elevated cards with hover lift; borderless `#F5F4F0` table header strips with generous `46px–50px` row breathing room and zero stiff spreadsheet dividers.
- **Interactive Controls**: Pill-track segmented controls (`#F0EFEA` groove + floating `#FFFFFF` active pill) and vibrant Cobalt primary actions (`#2563EB`) instead of pure black buttons.
