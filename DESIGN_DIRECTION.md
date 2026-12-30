# DCC Lite Chart — UI/UX Design Direction

**Status:** Approved and implemented on `beta` branch (unstaged, uncommitted)
**Theme:** Unified Dark Terminal

---

## Design Decisions

### 1. Colour System

| Token | Hex | Usage |
|-------|-----|-------|
| SURFACE | `#0B0F17` | App background, WebView chart background |
| SURFACE_ELEVATED | `#121926` | Cards, bottom sheets, native header bar |
| SURFACE_SUBTLE | `#1A2332` | Inputs, subtle containers, button backgrounds |
| BORDER | `#222E40` | Dividers, strokes |
| BORDER_BRIGHT | `#344154` | Focused/active borders |
| ACCENT | `#D4C39E` | Primary actions, selected states, brand |
| ACCENT_DARK | `#141A24` | Text on accent |
| TEXT_PRIMARY | `#F3F4F6` | Primary body text |
| TEXT_SECONDARY | `#CBD5E1` | Secondary text |
| TEXT_MUTED | `#8E9BB0` | Muted/placeholder text |
| BULLISH | `#34D399` | Positive values, up candles |
| BEARISH | `#F87171` | Negative values, down candles |
| NEUTRAL | `#94A3B8` | Neutral values |

**Justification:** The previous theme mixed a light chart background (`#ece1cd`) with dark native chrome (`#101620`), creating a jarring visual seam. The unified dark theme eliminates this discontinuity and is appropriate for a financial terminal application used in various lighting conditions.

### 2. Typography

| Scale | Size | Usage |
|-------|------|-------|
| Caption | 10sp | Labels, captions, metadata |
| Label | 11sp | Symbol suffixes, small labels |
| Body | 12sp | Standard body text |
| Heading | 14sp | Section titles, sheet headers |
| Section | 16sp | Major headings |

**Justification:** The DCC table and TSM overlay previously used 6–9px text, below accessible readability thresholds. Minimum is now 11px. Monospace with tabular numerals (`tnum`) is used for prices so values align vertically.

### 3. Header Bar — Redesigned

**Before:** 8 competing controls (status dot, symbol pill + AI button, timeframe, reload, alerts, settings, draw) in one row.

**After:** 5 controls:
- Status dot + Symbol selector pill (core identity)
- Timeframe chip (frequently changed)
- Reload button (chart control)
- Settings button (chart settings)
- Draw button (drawing tools)
- Overflow button → bottom sheet with: Price Alerts, Drawing Tools, Chart Settings, AI News, API Settings

**Justification:** Reduces header clutter, groups secondary actions under a standard mobile overflow pattern, keeps frequently used controls immediately accessible.

### 4. Unified Bottom Sheet Component

All secondary sheets (timeframe, overflow, and partially watchlist/alerts) now use `UnifiedBottomSheet` which provides:
- Consistent drag handle
- Header with title + optional subtitle
- Surface background (`#121926`)
- 16dp padding
- Window insets handling (IME, navigation bar, cutout)
- Drag-to-dismiss gesture

**Justification:** Eliminates duplicated sheet-building code across 5+ locations, ensures visual consistency, reduces maintenance surface.

### 5. Chart / Chrome Unification

`chart.html` CSS variables updated to match native dark theme:
- `--bg-color: #ece1cd` → `#0B0F17`
- `--text-color: #2f3e46` → `#F3F4F6`
- `--line-color: #e6e1d5` → `#222E40`
- Chart config `cBg` → `#0F0F0F`, `cLines` → `#222E40`, `cText` → `#CBD5E1`
- Up candles `#F7F7F7`, down candles `#F87171`
- DCC table font: 9px → 11px
- TSM overlay: dark background, readable text, 11px minimum

**Justification:** Eliminates the light/dark boundary between native UI and WebView chart. Chart now reads as a single cohesive surface.

### 6. Information Density

- DCC table: 6–9px → 11px minimum font
- TSM overlay: 6–9px → 11px, dark background, higher contrast borders
- Legend: 8px → 11px

**Justification:** Previous sizes were below accessible readability thresholds on mobile devices.

### 7. Protected Systems (Untouched)

Per authorization boundaries, the following were NOT modified:
- Financial calculations
- DCC Master indicator logic
- OANDA API integration (`OandaClient.kt`, `OandaTokenStore.kt`, `NetworkUtils.kt`)
- Streaming connections
- Data persistence (`AlertStore`, SharedPreferences keys/formats)
- Existing trading functionality
- API credentials
- Existing user data

### 8. Files Changed

| File | Action | Summary |
|------|--------|---------|
| `app/src/main/java/com/oanda/litechart/ui/UiTheme.kt` | Created | Design tokens: colours, dimensions, typography, view helpers |
| `app/src/main/java/com/oanda/litechart/ui/UnifiedBottomSheet.kt` | Created | Reusable bottom sheet component with drag handle, header, insets |
| `app/src/main/java/com/oanda/litechart/MainActivity.kt` | Modified | Header redesign, overflow menu, UiTheme integration, timeframe sheet, partial watchlist/alerts restyle |
| `app/src/main/assets/chart.html` | Modified | Dark CSS variables, chart config colours, density fixes, settings modal dark theme |
| `app/src/main/res/values/themes.xml` | Modified | Updated theme colours to match design system |

### 9. Remaining Refinements (Follow-up)

- Watchlist sheet: some row colours still use hardcoded values
- Alerts sheet: many colours still hardcoded
- API dialog: uses hardcoded colours
- Empty/error states: not yet implemented
- No git commits or pushes made (awaiting authorization)

---

**Branch:** `beta` — development continues here with pre-releases. No changes promoted to `main`.