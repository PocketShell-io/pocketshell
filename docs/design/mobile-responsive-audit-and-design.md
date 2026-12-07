# Mobile-Responsive & Decluttered Android UI Audit and Design

## 1. Live Phone Screenshot Audit (Pixel 7a, 2026-12-07)

All three live screenshots captured from the maintainer's Pixel 7a (`1080 x 2400` px at `420 dpi` = `411.4 x 914.3 dp`, `2.625x` scale) were measured directly in device pixels and mapped back to CSS pixels / Android `dp`:

1. **`20261207-225626-01-Screenshot_20261207-235616.png` (In-session with floating `PROMPT` composer open, IME hidden)**
   - **Persistent desktop icon rail (`x = 0..148 px` = `57 dp`, 13.8% of viewport width):** Seven stacked desktop icons (`panel-left`, `arrow-left`, `folder`, `ports`, `usage`, `monitor`, `settings`) widened to `57 dp` (`48 dp` `--hit-min` + `8 dp` padding + `1 dp` border) permanently consume the left edge of the phone screen.
   - **Desktop tab bar (`y = 115..262 px` = `56 dp` tall):** Renders tab close `x` affordances (`git-bots-management x`), `+`, and pane-capture icons designed for mouse pointers.
   - **Oversized terminal text (`33 columns` total):** With `411.4 dp - 57 dp (rail) - 16 dp (padding) - 14 dp (scrollbar) = 324.4 dp` divided by `16 px` JetBrains Mono (`9.6 dp/cell`), only **33 columns** fit across the screen (`324.4 / 9.6 = 33.79`). Every CLI header and status line wraps or truncates after ~31 characters (`alexey.s.grigoriev@gmail.com (G`, `Press Shift+Tab to switch`).
   - **Floating desktop composer overload and row collision:** The floating `PROMPT` window card renders an error banner (`Attachment upload failed: Connect before uploading attachments..`) directly overlapping the draft textarea text, a truncated desktop keyboard shortcut hint (`Ente...`), and a redundant floating `(v)` toggle circle in a `52 dp` dead band below `Send`.

2. **`20261207-225646-01-Screenshot_20261207-235637.png` (In-session with `PROMPT` composer and Android soft keyboard open)**
   - **Severe vertical suffocation:** The soft keyboard occupies the bottom ~42% of the display while the open floating `PROMPT` card (`PROMPT ^ x` header + padded textarea + `Enter send · Shift+...` desktop hint + `52 dp` `(v)` button clearance below `Send`) occupies most of the remaining space, leaving only ~7 wrapped 33-column terminal lines visible while the agent is actively running.
   - **Viewport scroll under status bar:** The persistent left rail scrolls upward under the `23:56` Android status-bar clock.

3. **`20261207-225825-01-Screenshot_20261207-235819.png` (In-session with composer collapsed to floating `(^)` FAB)**
   - **Cramped 33-column output:** Even with the keyboard and composer closed, the `57 dp` left rail and `16 px` terminal cell size force every agent progress line to truncate (`Thought for 1m 2s (Target...)`, `Ran 8 commands (+5 · sourc...)`, `Tip: Press ctrl+r to review pen`).
   - **Missing touch terminal keys & floating corner occlusion:** No fast-key dock (`Esc`, `Tab`, arrows, `Ctrl+C`) is visible, while the floating `(^)` chip overlays bottom-right terminal cells.

### Why the Installed Phone Build Still Showed Pre-S2 Chrome + What Remained Overloaded on `main`

- **Artifact gap:** The newest published preview APK on GitHub Releases remained `v0.6.0-rc2` (plus a Nov 18 post-S1 / pre-S2 install on device), predating compact workspace chrome (`#3203`), `12 px` compact terminal density + symbol fallback (`#3193`), composer draft-floor scrolling (`core #82`), and the tap-only fast-key dock (`#3206`).
- **Remaining mobile overload on `main` (`a689a9f1c` / `pocketshell-core` `0ea3fd1`):**
  1. `PromptComposer` on compact (`<= 640px`) still rendered as a floating desktop window with 8 resize grips, outer margins, a draggable header, desktop shortcut copy (`Enter send · Shift+Enter newline · Ctrl+↑↓ history`), and a `52 dp` `keepOut` dead band beneath `Send` for a duplicate `.rail` button.
  2. `useComposerStore` defaulted `mode` to `'docked'` even on fresh compact phone viewports, covering half the terminal immediately upon opening a session.
  3. `VoiceComposerLauncher` stacked a `56 x 56 dp` filled cyan FAB high above `.rail` (`112 dp` above the fast-key dock), competing visually with terminal text and violating Dakit's one-primary-accent rule.
  4. `HostPickerView` (`20 px` bold `h1`, `32 px x 24 px` outer padding) and `CompactAppBar` (`15 px` bold title) used oversized desktop typography/margins on narrow screens, while `UsageView` used a fixed `584 px`-minimum 4-column grid that overflowed horizontally on `360–412 dp` phones.
  5. Android `MainActivity` did not lock `WebSettings.setTextZoom(100)`, allowing Android system `fontScale > 1.0` to double-inflate CSS UI chrome and xterm cells inside fixed `dp` bars even when `compactTerminalFontSize` (`12 px`) is active.

---

## 2. Dakit Layout & Responsive Architecture Plan

### Architectural Boundary (D42 & D44)

- **Shared core (`PocketShell-io/pocketshell-core`):** Retains 100% of session, SSH, draft, attachment, and store logic. Only responsive presentation rules in `packages/ui` adapt under `useLayoutClass() === 'compact'` / `@media (max-width: 640px)`.
- **Desktop unchanged (D44):** Fine-pointer and `> 640px` medium/expanded layouts keep their exact geometry, 8-edge resizable floating composer card, 4-column usage table, and snapshot-verified token metrics.
- **Android shell (`PocketShell-io/pocketshell`):** Owns mobile-only extensions (`FastKeysDock`, `VoiceComposerLauncher`, `ComposerDictation`, `AndroidUploadChips`) and native `WebView` host configuration (`MainActivity.lockWebViewTextZoom`).

### Dakit Principles Applied

1. **One primary action per visible surface:**
   - **Terminal active (composer hidden):** Clean edge-to-edge `12 px` JetBrains Mono + PocketShell Symbols grid (`56–57` columns at `412 dp`, `49` columns at `360 dp`, `2 dp` side gutters), compact top bar (`<-`, folder switcher, `More`), bottom 6-cell `48 dp` fast-key dock, and quiet dark-surface `48 x 48 dp` mic + compose triggers sitting horizontally in a single bottom-right row (`var(--surface-2)` instead of competing filled cyan FABs).
   - **Composer open (bottom sheet):** Full-width docked bottom sheet (`border-radius: 14px 14px 0 0`, `--composer-inset: 0px`) flush above `FastKeysDock` / soft keyboard, with **`Send`** (`var(--accent)`) as the single filled primary CTA.
2. **Minimal clutter:**
   - Removed 8 desktop resize grips, header drag-move, `Enter send · Shift+Enter newline · Ctrl+↑↓ history` hint text, and the `52 dp` duplicate `.rail` `keepOut` dead zone on `compact`.
   - Defaulted fresh phone sessions to `mode: 'hidden'` so terminal output is unobstructed on arrival, and auto-collapsed the compact sheet after a delivered `Send` (`enter: true`) while keeping `Insert` (`enter: false`) open for dictation review.
   - Converted `UsageView` under `<= 640px` from a `584 px` 4-column table into stacked per-provider sections (`64px` window | flexible meter | right-aligned reset time) with zero horizontal overflow at `360 dp`.
3. **Right-sized mobile typography & touch hygiene:**
   - Locked Android `WebView` `textZoom` to `100` so CSS `px` maps `1:1` to `dp` while preserving in-app terminal (`8–32 px`, `0.5 px` step) and editor font-size settings.
   - Right-sized compact `HostPickerView` (`15 px` wordmark, `14 px` host names, `12 x 16 dp` gutters) and `CompactAppBar` (`14 px` semibold title) while preserving `>= 48 x 48 dp` coarse hit targets (`--hit-min: 48px`) and suppressing accidental Android text-selection callouts on app chrome.
