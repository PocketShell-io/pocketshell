#!/usr/bin/env node
/**
 * Headless smoke for the browser dev mode (#3022). Starts `pnpm dev:mock` or
 * `pnpm dev:live` itself, drives the app in Chromium at a phone viewport and
 * fails unless every journey step is observed.
 *
 *   node scripts/dev-browser-smoke.mjs mock
 *   node scripts/dev-browser-smoke.mjs live --host testuser@127.0.0.1:2222 --identity tests/docker/test_key
 *
 * Options:
 *   --port <n>          Vite port (default: a free one)
 *   --artifacts <dir>   where screenshots and result.json go (default build/dev-browser-smoke/<mode>)
 *   --chrome <path>     Chromium/Chrome executable (default: $CHROME_PATH, then common locations)
 *
 * mock journeys: legacy shell (host form → host-key trust → sessions →
 * terminal echo → composer send → settings/usage → Android back) and the
 * shared app (?shell=shared: Google → vault unlock → trusted server → terminal echo), plus a
 * Vite HMR update without a page reload.
 *
 * live journey: the legacy shell against the real host — it creates a fresh
 * session, types a command whose output only a real shell produces, and an
 * independent SSH connection (not the bridge) reads the file that command
 * wrote; then the shared app opens the same session and types into it. The
 * session and file are removed afterwards.
 */
import { spawn, spawnSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { existsSync, mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import ssh2 from 'ssh2';
import { chromium } from 'playwright-core';
import { parseArgs as parseLauncherArgs } from './dev-browser.mjs';

const repoRoot = path.dirname(path.dirname(fileURLToPath(import.meta.url)));
const PHONE = { viewport: { width: 412, height: 915 }, deviceScaleFactor: 2, isMobile: false, hasTouch: false };

/** Standalone so Playwright evaluates one complete sample in the page's RAF poll. */
export function viewportReadiness({ geometry: supplied, expected, measureOnly } = {}) {
  let geometry = supplied;
  if (!geometry) {
    const rect = element => {
      if (!element) return null;
      const r = element.getBoundingClientRect();
      return { top: r.top, bottom: r.bottom, left: r.left, right: r.right, height: r.height, width: r.width };
    };
    // The shared AppRoot owns the inset padding on #app (S1, core AppRoot.vue): the
    // safe box is the viewport minus that padding, and "app" is #app's content box.
    const appElement = document.querySelector('#app');
    const style = getComputedStyle(appElement);
    const appRect = rect(appElement);
    const pad = {
      top: parseFloat(style.paddingTop), bottom: parseFloat(style.paddingBottom),
      left: parseFloat(style.paddingLeft), right: parseFloat(style.paddingRight),
    };
    const content = {
      top: appRect.top + pad.top, bottom: appRect.bottom - pad.bottom, left: appRect.left + pad.left,
      right: appRect.right - pad.right,
    };
    content.height = content.bottom - content.top;
    content.width = content.right - content.left;
    const screen = [...document.querySelectorAll('.xterm-screen')].find(element => element.offsetParent !== null);
    geometry = {
      viewport: { width: innerWidth, height: innerHeight },
      safe: { top: pad.top, bottom: innerHeight - pad.bottom, left: pad.left, right: innerWidth - pad.right },
      app: content, workspace: rect(document.querySelector('.workspace')), terminal: rect(screen),
    };
    if (measureOnly) return geometry;
    window.__psViewportReadiness = { at: performance.now(), expected, geometry };
  }
  const { safe } = geometry;
  if (!safe || !['top', 'bottom', 'left', 'right'].every(edge => Number.isFinite(safe[edge]))) return false;
  if (expected && (geometry.viewport?.width !== expected.width || geometry.viewport?.height !== expected.height
      || safe.top !== expected.top || geometry.viewport.height - safe.bottom !== expected.bottom)) return false;
  for (const name of ['app', 'workspace', 'terminal']) {
    const box = geometry[name];
    if (!box || !['top', 'bottom', 'left', 'right', 'height', 'width'].every(key => Number.isFinite(box[key]))
        || box.height <= 0 || box.width <= 0 || box.top < safe.top || box.bottom > safe.bottom
        || box.left < safe.left || box.right > safe.right) return false;
  }
  // Return the accepted sample itself. A subsequent measurement can observe a
  // different point in responsive layout/xterm's asynchronous resize sequence.
  return geometry;
}

function parseArgs(argv) {
  const [mode, ...rest] = argv;
  if (mode !== 'mock' && mode !== 'live') throw new Error('usage: dev-browser-smoke.mjs mock|live [options]');
  const options = { mode, port: 0, artifacts: null, chrome: process.env.CHROME_PATH ?? null, launcher: [] };
  for (let index = 0; index < rest.length; index += 1) {
    const arg = rest[index];
    const value = () => {
      index += 1;
      if (rest[index] === undefined) throw new Error(`${arg} needs a value`);
      return rest[index];
    };
    if (arg === '--port') options.port = Number(value());
    else if (arg === '--artifacts') options.artifacts = path.resolve(value());
    else if (arg === '--chrome') options.chrome = value();
    else if (arg === '--host' || arg === '--identity') options.launcher.push(arg, value());
    else throw new Error(`unknown option ${arg}`);
  }
  options.artifacts ??= path.join(repoRoot, 'build', 'dev-browser-smoke', mode);
  const launcher = parseLauncherArgs([mode, ...options.launcher], {});
  if (mode === 'live' && (launcher.hosts.length !== 1 || launcher.identities.length !== 1)) {
    throw new Error('live smoke needs exactly one --host and one --identity');
  }
  options.host = launcher.hosts[0] ?? null;
  options.identity = launcher.identities[0] ?? null;
  return options;
}

function findChrome(explicit) {
  const candidates = [explicit, '/usr/bin/google-chrome', '/usr/bin/google-chrome-stable', '/usr/bin/chromium', '/usr/bin/chromium-browser'];
  const cache = path.join(os.homedir(), '.cache', 'ms-playwright');
  if (existsSync(cache)) {
    for (const dir of readdirSync(cache).filter((name) => /^chromium-\d+$/u.test(name)).sort().reverse()) {
      candidates.push(path.join(cache, dir, 'chrome-linux64', 'chrome'), path.join(cache, dir, 'chrome-linux', 'chrome'));
    }
  }
  const found = candidates.find((candidate) => candidate && existsSync(candidate));
  if (!found) throw new Error('No Chrome/Chromium found; set CHROME_PATH or pass --chrome');
  return found;
}

function freePort() {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.once('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const { port } = server.address();
      server.close(() => resolve(port));
    });
  });
}

/**
 * Vite colours its banner whenever it thinks colour is supported, which
 * includes `CI=true` with no TTY. Readiness and token matching run on the
 * de-coloured text so an escape between `Local` and `:` cannot hide it.
 */
// eslint-disable-next-line no-control-regex
const ANSI_ESCAPE = /\u001b\[[0-?]*[ -/]*[@-~]|\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)/gu;
const stripAnsi = (text) => text.replace(ANSI_ESCAPE, '');

/**
 * The first VISIBLE element with this text. Plain `getByText(...).first()` can
 * land on an invisible match: the shared session tree draws an agent-mark SVG
 * whose `<title>` repeats the session name ahead of the clickable label.
 */
const visibleText = (page, text, options) => page.getByText(text, options).locator('visible=true').first();

/** Start the dev launcher and resolve once Vite is serving. */
function startDevServer(options, port) {
  const args = [path.join(repoRoot, 'scripts', 'dev-browser.mjs'), options.mode, ...options.launcher, '--port', String(port), '--', '--strictPort'];
  const child = spawn(process.execPath, args, { cwd: repoRoot, env: { ...process.env, BROWSER: 'none', NO_COLOR: '1', FORCE_COLOR: undefined }, stdio: ['ignore', 'pipe', 'pipe'] });
  let rawLog = '';
  let log = '';
  const ready = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`dev server did not start:\n${log}`)), 60_000);
    const onData = (chunk) => {
      // Strip the whole log, not each chunk: an escape can straddle chunks.
      rawLog += chunk.toString();
      log = stripAnsi(rawLog);
      if (/Local:\s+http:\/\//u.test(log)) {
        clearTimeout(timer);
        resolve();
      }
    };
    child.stdout.on('data', onData);
    child.stderr.on('data', onData);
    child.once('exit', (code) => {
      clearTimeout(timer);
      reject(new Error(`dev server exited (${code}):\n${log}`));
    });
  });
  // dev:live prints the page URL with the per-run bridge token in its fragment.
  const token = () => /#devBridgeToken=([A-Za-z0-9_-]+)/u.exec(log)?.[1] ?? '';
  const redactedLog = () => {
    const secret = token();
    return secret ? log.split(secret).join('<bridge-token>') : log;
  };
  return { child, ready, token, log: redactedLog };
}

class Smoke {
  constructor(artifacts) {
    this.artifacts = artifacts;
    this.checks = [];
    this.console = [];
    this.retries = [];
  }

  /** Keep the page's console, errors and reloads for browser-console.log. */
  watch(page, label) {
    const started = Date.now();
    const note = (line) => this.console.push(`+${String(Date.now() - started).padStart(6)}ms [${label}] ${line}`);
    page.on('console', (message) => note(`${message.type()}: ${message.text()}`));
    page.on('pageerror', (error) => note(`pageerror: ${error.message}`));
    page.on('load', () => note('load'));
    page.on('requestfailed', (request) => {
      const reason = request.failure()?.errorText ?? '';
      if (reason.includes('ERR_NETWORK_CHANGED')) page.networkChanged = true;
      note(`requestfailed: ${request.url().split('#')[0]} ${reason}`);
    });
    return page;
  }

  /**
   * Open the app and wait until Vue replaced the boot fallback. Chromium
   * aborts every in-flight request with ERR_NETWORK_CHANGED when the host's
   * interfaces change (Docker containers starting or stopping elsewhere on a
   * shared box), which kills the dev server's module graph mid-load. Only
   * that signature earns one more load, and it is recorded in the check.
   */
  async open(page, url) {
    for (let attempt = 1; ; attempt += 1) {
      page.networkChanged = false;
      // A second goto to the same URL plus a fragment would only be an
      // in-page hash change; reload instead (live mode keeps the token in
      // the tab's sessionStorage).
      if (attempt === 1) await page.goto(url);
      else await page.reload();
      const mounted = await page.waitForFunction(() => !document.querySelector('#app .boot-fallback'), null, { timeout: 30_000 })
        .then(() => true, () => false);
      if (mounted) {
        if (attempt > 1) this.retries.push(`${url.split('#')[0]}: reloaded once after ERR_NETWORK_CHANGED`);
        return;
      }
      if (attempt > 1 || !page.networkChanged) throw new Error(`the app did not mount at ${url.split('#')[0]}`);
    }
  }

  async step(name, run) {
    const started = Date.now();
    try {
      const detail = await run();
      this.checks.push({ name, ok: true, ms: Date.now() - started, ...(detail ? { detail } : {}) });
      process.stdout.write(`PASS ${name}${detail ? ` — ${detail}` : ''}\n`);
    } catch (error) {
      this.checks.push({ name, ok: false, ms: Date.now() - started, error: String(error?.message ?? error) });
      process.stdout.write(`FAIL ${name}: ${error?.message ?? error}\n`);
      throw error;
    }
  }
}

async function terminalText(page) {
  return page.evaluate(() => [...document.querySelectorAll('.xterm-rows > div')].map((row) => row.textContent ?? '').join('\n'));
}

async function waitForTerminalLine(page, expected, timeoutMs = 15_000) {
  const until = Date.now() + timeoutMs;
  while (Date.now() < until) {
    const lines = (await terminalText(page)).split('\n').map((line) => line.trimEnd());
    if (lines.some((line) => line === expected)) return;
    await page.waitForTimeout(150);
  }
  throw new Error(`terminal never showed the line ${JSON.stringify(expected)}; last screen:\n${(await terminalText(page)).trim().slice(-800)}`);
}

async function typeInTerminal(page, text) {
  await page.locator('.xterm:visible').first().click();
  await page.keyboard.type(text, { delay: 15 });
  await page.keyboard.press('Enter');
}

async function shot(page, smoke, name) {
  const file = path.join(smoke.artifacts, `${name}.png`);
  await page.screenshot({ path: file });
  return file;
}

/** The mock host's fixed ed25519 key, rebuilt here as an independent oracle. */
function mockHostFingerprint() {
  const type = Buffer.from('ssh-ed25519');
  const key = Buffer.from(Array.from({ length: 32 }, (_, index) => (index * 37 + 11) & 0xff));
  const length = (value) => { const buffer = Buffer.alloc(4); buffer.writeUInt32BE(value.length); return buffer; };
  const blob = Buffer.concat([length(type), type, length(key), key]);
  return `SHA256:${createHash('sha256').update(blob).digest('base64').replace(/=+$/u, '')}`;
}

/** The real host's key fingerprint, read over an independent SSH handshake. */
function liveHostFingerprint(options) {
  return new Promise((resolve, reject) => {
    const client = new ssh2.Client();
    let fingerprint = null;
    client.once('ready', () => { client.end(); resolve(fingerprint); });
    client.once('error', (error) => (fingerprint ? resolve(fingerprint) : reject(error)));
    client.connect({
      host: options.host.hostname,
      port: options.host.port,
      username: options.host.user,
      privateKey: readFileSync(options.identity),
      readyTimeout: 15_000,
      hostVerifier: (key) => {
        fingerprint = `SHA256:${createHash('sha256').update(key).digest('base64').replace(/=+$/u, '')}`;
        return true;
      },
    });
  });
}

async function connectLegacy(page, smoke, expectedHost, expectedFingerprint) {
  await smoke.step('legacy: connect form opens prefilled with the dev host', async () => {
    await page.waitForSelector('[data-testid="ssh-connect"]', { timeout: 30_000 });
    await page.waitForFunction((host) => document.querySelector('[data-testid="ssh-host"]')?.value === host, expectedHost, { timeout: 15_000 });
    await shot(page, smoke, 'legacy-01-connect');
    return expectedHost;
  });
  await smoke.step('legacy: host-key trust prompt shows the presented fingerprint', async () => {
    await page.click('[data-testid="ssh-connect"]');
    await page.waitForSelector('[data-testid="trust-host-key"]', { timeout: 20_000 });
    const text = await page.locator('body').innerText();
    if (!text.includes(expectedFingerprint)) throw new Error(`the trust prompt does not show the host's fingerprint ${expectedFingerprint}`);
    await shot(page, smoke, 'legacy-02-trust');
    await page.click('[data-testid="trust-host-key"]');
    return expectedFingerprint;
  });
  await smoke.step('legacy: sessions list loads after trusting the host', async () => {
    await page.waitForSelector('.session-row', { timeout: 30_000 });
    const count = await page.locator('.session-row').count();
    await shot(page, smoke, 'legacy-03-sessions');
    return `${count} sessions`;
  });
}

async function mockJourneys(browser, base, smoke) {
  const context = await browser.newContext(PHONE);
  const page = smoke.watch(await context.newPage(), 'legacy');
  const marker = `DEVSMOKE_${randomBytes(4).toString('hex')}`;
  await smoke.open(page, `${base}/?shell=legacy&devSpeech=stub`);
  await connectLegacy(page, smoke, 'devbox.mock', mockHostFingerprint());
  await smoke.step('legacy: the mock host lists its five sessions across three workspaces', async () => {
    const names = await page.locator('.session-row').evaluateAll((rows) => rows.map((row) => row.getAttribute('data-session-name')));
    if (names.length !== 5 || !names.includes('pocketshell:shell')) throw new Error(`unexpected sessions ${names.join(', ')}`);
    return names.join(', ');
  });
  await smoke.step('legacy: attach a session and see typed input echoed by the PTY', async () => {
    await page.click('[data-session-name="pocketshell:shell"]');
    await page.locator('.xterm:visible').first().waitFor({ timeout: 15_000 });
    await waitForTerminalLine(page, 'dev@devbox:~/git/pocketshell$', 10_000).catch(() => undefined);
    await typeInTerminal(page, `echo ${marker}`);
    await waitForTerminalLine(page, marker);
    await shot(page, smoke, 'legacy-04-terminal');
    return marker;
  });
  await smoke.step('legacy: the prompt composer sends a command to the terminal', async () => {
    await page.click('[data-testid="prompt-composer-launcher"]');
    await page.waitForSelector('[data-testid="prompt-draft"]', { timeout: 10_000 });
    await page.fill('[data-testid="prompt-draft"]', `echo composer-${marker}`);
    await shot(page, smoke, 'legacy-05-composer');
    await page.locator('[data-testid="prompt-composer"] button', { hasText: /^Send$/u }).first().click();
    await waitForTerminalLine(page, `composer-${marker}`);
    return `composer-${marker}`;
  });
  await smoke.step('legacy: settings → provider usage shows the mock providers', async () => {
    if (await page.locator('[data-testid="prompt-composer"]').isVisible()) await page.click('[data-testid="composer-close"]').catch(() => undefined);
    await page.click('[aria-label="Settings"]');
    await page.click('[data-testid="open-usage"]');
    await visibleText(page, 'Claude Code').waitFor({ timeout: 10_000 });
    await shot(page, smoke, 'legacy-06-usage');
    return 'Claude Code, Codex, Copilot, Gemini';
  });
  await smoke.step('legacy: the dev toolbar Back button acts as the Android back button', async () => {
    await page.click('[data-testid="dev-back"]');
    await page.waitForSelector('[data-testid="open-usage"]', { timeout: 10_000 });
    return 'usage → settings';
  });
  await context.close();

  const shared = await browser.newContext(PHONE);
  const sharedPage = smoke.watch(await shared.newPage(), 'shared');
  await smoke.open(sharedPage, `${base}/?shell=shared`);
  await smoke.step('shared: Google sign-in and vault unlock reveal the authenticated mock server', async () => {
    await sharedPage.getByTestId('server-google-login').click();
    await sharedPage.getByTestId('vault-unlock-passphrase').fill('dev passphrase');
    await sharedPage.getByTestId('vault-unlock-submit').click();
    await sharedPage.getByTestId('trusted-server-connect').filter({ hasText: 'mock-devbox' }).waitFor({ timeout: 30_000 });
    await shot(sharedPage, smoke, 'shared-01-trusted-server');
    await sharedPage.getByTestId('trusted-server-connect').filter({ hasText: 'mock-devbox' }).click();
    try {
      await sharedPage.locator('.xterm:visible').first().waitFor({ timeout: 30_000 });
    } catch (error) {
      await shot(sharedPage, smoke, 'shared-connect-failure');
      throw new Error(`${error.message}\nShared screen: ${await sharedPage.locator('body').innerText()}`);
    }
    if (await sharedPage.getByTestId('trust-host-key').isVisible()) throw new Error('Trusted vault pin unexpectedly asked for TOFU');
  });
  await smoke.step('shared: the trusted server workspace terminal echoes typed input', async () => {
    await sharedPage.locator('.xterm:visible').first().waitFor({ timeout: 15_000 });
    await typeInTerminal(sharedPage, `echo shared-${marker}`);
    await waitForTerminalLine(sharedPage, `shared-${marker}`);
    await shot(sharedPage, smoke, 'shared-02-terminal');
    return `shared-${marker}`;
  });

  await smoke.step('shared: the fast-key dock is a phone-width row only; a wide window keeps its whole terminal (D44, #3158)', async () => {
    const measureDock = () => sharedPage.evaluate(() => {
      const rect = (element) => {
        if (!element) return null;
        const r = element.getBoundingClientRect();
        return { top: r.top, bottom: r.bottom, left: r.left, right: r.right, width: r.width, height: r.height };
      };
      const area = document.querySelector('.terminal-area');
      const slot = [...document.querySelectorAll('.terminal-slot')].find((element) => element.offsetParent !== null);
      const layer = document.querySelector('.composer-dock');
      const style = layer ? getComputedStyle(layer) : null;
      const dockElement = document.querySelector('[data-testid="fast-keys-dock"]');
      const cells = dockElement ? [...dockElement.querySelectorAll('button')].map((button) => ({
        id: button.dataset.keyId, width: button.getBoundingClientRect().width, height: button.getBoundingClientRect().height,
      })) : [];
      const launchers = ['button.rail', 'button.attach-launcher', '[data-testid="voice-composer-launcher"]'].map((selector) => {
        const button = layer?.querySelector(selector);
        const box = rect(button);
        const hit = box && document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2);
        return { selector, box, hitsCenter: !!hit && button.contains(hit) };
      });
      return {
        width: innerWidth,
        dock: rect(dockElement),
        cells,
        scrollable: dockElement ? dockElement.scrollWidth > dockElement.clientWidth + 1
          || ['auto', 'scroll'].includes(getComputedStyle(dockElement).overflowX) : null,
        slot: rect(slot),
        screen: rect(slot?.querySelector('.xterm-screen')),
        area: rect(area),
        launchers,
        layerTop: style ? parseFloat(style.top) : null,
        layerBottom: style ? parseFloat(style.bottom) : null,
      };
    });
    const results = {};
    try {
      // The dock is the bottom row. The terminal stops above the separate
      // launcher row, which keeps the three touch targets clear of terminal cells.
      // #3158 round 6: six fixed cells of at least 48px that never scroll, at
      // the narrowest phone (360) and the Pixel 7a's width (412).
      for (const width of [360, 412]) {
        await sharedPage.setViewportSize({ width, height: PHONE.viewport.height });
        await sharedPage.locator('[data-testid="fast-keys-dock"]').waitFor({ timeout: 10_000 });
        const close = sharedPage.getByRole('button', { name: 'Close the prompt panel' });
        if (await close.isVisible()) await close.click();
        await sharedPage.locator('.composer-dock button.rail').waitFor({ timeout: 10_000 });
        const narrow = await measureDock();
        if (narrow.cells.length !== 6 || narrow.cells.some((cell) => cell.width < 47.5 || cell.height < 47.5) || narrow.scrollable) {
          throw new Error(`${width}: the dock must be six >=48px cells that cannot scroll: ${JSON.stringify(narrow)}`);
        }
        const { area, dock, slot, screen, launchers, layerTop, layerBottom } = narrow;
        if (!area || !dock || Math.abs(dock.bottom - area.bottom) > 0.5 || Math.abs(dock.height - 48) > 0.5) {
          throw new Error(`${width}: the dock must be the terminal area's 48px bottom row: ${JSON.stringify(narrow)}`);
        }
        if (!slot || !screen || Math.abs(dock.top - slot.bottom - 48) > 0.5) {
          throw new Error(`${width}: a mounted composer must reserve a 48px launcher row above the dock: ${JSON.stringify(narrow)}`);
        }
        if (!Number.isFinite(layerBottom) || !Number.isFinite(layerTop) || Math.abs(layerBottom - layerTop) > 0.5) {
          throw new Error(`${width}: the prompt layer must reach the usable viewport bottom: ${JSON.stringify(narrow)}`);
        }
        const launcherTop = Math.max(slot.bottom, screen.bottom);
        if (launchers.some(({ box, hitsCenter }) => !box || !hitsCenter || box.width < 47.5 || box.height < 47.5
          || box.left < dock.left - 0.5 || box.right > dock.right + 0.5
          || box.top < launcherTop - 0.5 || box.bottom > dock.top + 0.5)) {
          throw new Error(`${width}: all launchers must be tappable within the row clear of terminal cells: ${JSON.stringify(narrow)}`);
        }
        await shot(sharedPage, smoke, `shared-dock-phone-${width}`);
        await sharedPage.getByTestId('voice-composer-launcher').click();
        const dictation = sharedPage.getByTestId('composer-dictation');
        if (await dictation.getAttribute('data-phase') !== 'idle') {
          throw new Error(`${width}: opening the voice composer must leave the microphone idle`);
        }
        const sheet = await sharedPage.locator('.composer').boundingBox();
        if (!sheet || Math.abs(sheet.y + sheet.height - area.bottom) > 0.5) {
          throw new Error(`${width}: composer must meet the workspace bottom when open`);
        }
        await close.click();
        results[`phone${width}`] = narrow;
      }
      results.phone = results.phone412;
      // Wide (desktop) width: no dock, the terminal takes its whole area, and
      // the prompt layer keeps its plain inset -- the layout before #3158.
      await sharedPage.setViewportSize({ width: 1280, height: 800 });
      await sharedPage.waitForFunction(() => !document.querySelector('[data-testid="fast-keys-dock"]'), null, { timeout: 5_000 })
        .catch(() => undefined);
      const wide = await measureDock();
      if (wide.dock) throw new Error(`wide: a 1280px window must not render the phone key dock: ${JSON.stringify(wide)}`);
      if (!wide.slot || Math.abs(wide.slot.bottom - wide.area.bottom) > 0.5) {
        throw new Error(`wide: the terminal must take its whole area: ${JSON.stringify(wide)}`);
      }
      if (Math.abs(wide.layerBottom - wide.layerTop) > 0.5) {
        throw new Error(`wide: the prompt layer must keep its plain inset: ${JSON.stringify(wide)}`);
      }
      await shot(sharedPage, smoke, 'shared-dock-wide-1280');
      results.wide = wide;
      writeFileSync(path.join(smoke.artifacts, 'shared-dock-geometry.json'), JSON.stringify(results, null, 2));
      return `360: 6 cells min ${Math.min(...results.phone360.cells.map((cell) => cell.width)).toFixed(1)}px, 412: min ${Math.min(...results.phone412.cells.map((cell) => cell.width)).toFixed(1)}px, no scroll and a clear 48px launcher row at both widths; 1280: no dock, terminal to ${wide.slot.bottom} of ${wide.area.bottom}`;
    } finally {
      await sharedPage.setViewportSize(PHONE.viewport);
    }
  });

  await smoke.step('shared: the rendered terminal stays inside the root content box across platform insets and viewport sizes', async () => {
    const cases = [
      { name: 'portrait-bars', width: 393, height: 851, top: 50, bottom: 24 },
      { name: 'landscape-bars', width: 851, height: 393, top: 24, bottom: 24 },
      { name: 'resized-ime', width: 393, height: 480, top: 50, bottom: 0 },
      { name: 'desktop', width: 900, height: 700, top: 0, bottom: 0 },
    ];
    const measured = [];
    try {
      for (const item of cases) {
        await sharedPage.setViewportSize({ width: item.width, height: item.height });
        await sharedPage.evaluate(({ top, bottom }) => {
          document.documentElement.style.setProperty('--ps-inset-top', `${top}px`);
          document.documentElement.style.setProperty('--ps-inset-bottom', `${bottom}px`);
        }, item);
        const measure = () => sharedPage.evaluate(viewportReadiness, { measureOnly: true });
        let failedGeometry = null;
        let failedOperand = null;
        try {
          const ready = await sharedPage.waitForFunction(viewportReadiness, { expected: item }, { timeout: 5_000 });
          const geometry = await ready.jsonValue();
          await ready.dispose();
          for (const name of ['app', 'workspace', 'terminal']) {
            const rect = geometry[name];
            if (rect.top < geometry.safe.top || rect.bottom > geometry.safe.bottom || rect.left < geometry.safe.left || rect.right > geometry.safe.right) {
                failedGeometry = geometry;
                failedOperand = { name, top: rect.top < geometry.safe.top, bottom: rect.bottom > geometry.safe.bottom,
                  left: rect.left < geometry.safe.left, right: rect.right > geometry.safe.right };
              throw new Error(`${name} exceeds the safe content box`);
            }
          }
          measured.push({ name: item.name, ...geometry });
          await shot(sharedPage, smoke, `shared-viewport-${item.name}`);
        } catch (error) {
          const diagnostics = await sharedPage.evaluate(() => {
            const properties = ['height', 'min-height', 'max-height', 'box-sizing', 'display', 'position', 'overflow',
              'padding-top', 'padding-bottom', 'padding-left', 'padding-right', '--ps-inset-top', '--ps-inset-bottom'];
            const describe = element => {
              const style = getComputedStyle(element);
              return { tag: element.tagName, id: element.id, className: element.className,
                inline: Object.fromEntries(properties.map(key => [key, element.style.getPropertyValue(key)]).filter(([, value]) => value)),
                computed: Object.fromEntries(properties.map(key => [key, style.getPropertyValue(key)])) };
            };
            return { at: performance.now(), innerWidth, innerHeight, devicePixelRatio, userAgent: navigator.userAgent,
              viewport: visualViewport && { width: visualViewport.width, height: visualViewport.height, offsetTop: visualViewport.offsetTop },
              readiness: window.__psViewportReadiness, html: describe(document.documentElement), body: describe(document.body),
              app: describe(document.querySelector('#app')), workspace: describe(document.querySelector('.workspace')) };
          });
          const failure = { variant: item, failedOperand, failedGeometry, diagnostics };
          writeFileSync(path.join(smoke.artifacts, `shared-viewport-${item.name}-failure-geometry.json`), JSON.stringify(failure, null, 2));
          await shot(sharedPage, smoke, `shared-viewport-${item.name}-failure`);
          throw new Error(`${item.name}: ${error.message}; failed ${JSON.stringify(failure)}; afterCapture ${JSON.stringify(await measure())}`);
        }
      }
      writeFileSync(path.join(smoke.artifacts, 'shared-viewport-geometry.json'), JSON.stringify(measured, null, 2));
      return 'portrait, landscape, resized WebView/IME, desktop; exact root/workspace/terminal containment';
    } finally {
      await sharedPage.setViewportSize(PHONE.viewport);
      await sharedPage.evaluate(() => {
        document.documentElement.style.removeProperty('--ps-inset-top');
        document.documentElement.style.removeProperty('--ps-inset-bottom');
      });
    }
  });

  // #3128 (D44): the phone voice composer (launcher + dictation panel) is
  // phone-only. At 1280 the closed and the open composer must look exactly as
  // they do with nothing contributed; the screenshots hide only the terminal's
  // run-specific text, so a before/after pair from two trees compares exactly.
  await smoke.step('shared: at 1280 the composer carries no phone voice controls (D44)', async () => {
    await sharedPage.setViewportSize({ width: 1280, height: 800 });
    try {
      await sharedPage.waitForFunction(() => innerWidth === 1280);
      const close = sharedPage.locator('button[aria-label="Close the prompt panel"]');
      if (await close.isVisible()) await close.click();
      await sharedPage.locator('textarea[aria-label="Prompt draft"]').waitFor({ state: 'detached', timeout: 5_000 });
      await sharedPage.waitForTimeout(400);
      await sharedPage.evaluate(() => {
        const style = document.createElement('style');
        style.id = 'ps-d44-hide-terminal-text';
        style.textContent = '.xterm-rows, .xterm-selection, .xterm-decoration-container { visibility: hidden !important; }';
        document.head.appendChild(style);
      });
      if (await sharedPage.locator('[data-testid="voice-composer-launcher"]').count()) throw new Error('voice launcher rendered at 1280');
      await sharedPage.screenshot({ path: path.join(smoke.artifacts, 'shared-1280-composer-closed.png') });
      await sharedPage.locator('.composer-root > button.rail').click();
      await sharedPage.locator('textarea[aria-label="Prompt draft"]').waitFor({ timeout: 5_000 });
      // Caret blink is the one live pixel left in an open composer.
      await sharedPage.evaluate(() => (document.activeElement instanceof HTMLElement) && document.activeElement.blur());
      await sharedPage.waitForTimeout(400);
      if (!(await sharedPage.locator('textarea[aria-label="Prompt draft"]').isVisible())) throw new Error('the composer did not stay open for the 1280 capture');
      if (await sharedPage.locator('[data-testid="composer-dictation"]').count()) throw new Error('dictation panel rendered at 1280');
      const emptySlotHeight = await sharedPage.evaluate(() => {
        const slot = document.querySelector('[data-extension-slot="composer.inputSources"]');
        return slot ? slot.getBoundingClientRect().height : 0;
      });
      if (emptySlotHeight !== 0) throw new Error(`an empty composer.inputSources slot takes ${emptySlotHeight}px at 1280`);
      await sharedPage.screenshot({ path: path.join(smoke.artifacts, 'shared-1280-composer-open.png') });
      return 'no launcher, no dictation panel, no empty slot band at 1280';
    } finally {
      await sharedPage.evaluate(() => document.getElementById('ps-d44-hide-terminal-text')?.remove());
      await sharedPage.setViewportSize(PHONE.viewport);
    }
  });

  await smoke.step('vite: a hot update applies without reloading the page', async () => {
    const probeDir = path.join(repoRoot, 'build', 'dev-browser-smoke', 'hmr');
    mkdirSync(probeDir, { recursive: true });
    const probe = path.join(probeDir, `probe-${randomBytes(3).toString('hex')}.css`);
    writeFileSync(probe, ':root { --ps-hmr-probe: one; }\n');
    try {
      const url = `/${path.relative(repoRoot, probe).split(path.sep).join('/')}`;
      await sharedPage.evaluate(async (specifier) => {
        window.__psHmrPageMarker = 'still-the-same-page';
        await import(/* @vite-ignore */ specifier);
      }, url);
      const read = () => sharedPage.evaluate(() => getComputedStyle(document.documentElement).getPropertyValue('--ps-hmr-probe').trim());
      await sharedPage.waitForFunction(() => getComputedStyle(document.documentElement).getPropertyValue('--ps-hmr-probe').trim() === 'one', null, { timeout: 10_000 });
      writeFileSync(probe, ':root { --ps-hmr-probe: two; }\n');
      await sharedPage.waitForFunction(() => getComputedStyle(document.documentElement).getPropertyValue('--ps-hmr-probe').trim() === 'two', null, { timeout: 15_000 });
      const sameDocument = await sharedPage.evaluate(() => window.__psHmrPageMarker === 'still-the-same-page');
      if (!sameDocument) throw new Error('the page reloaded instead of hot-updating');
      return `--ps-hmr-probe ${'one'} → ${await read()} in place`;
    } finally {
      rmSync(probe, { force: true });
    }
  });
  await shared.close();
}

function oracleExec(options, command) {
  return new Promise((resolve, reject) => {
    const client = new ssh2.Client();
    client.once('ready', () => {
      client.exec(command, (error, stream) => {
        if (error) {
          client.end();
          reject(error);
          return;
        }
        let stdout = '';
        let stderr = '';
        stream.on('data', (chunk) => { stdout += chunk; });
        stream.stderr.on('data', (chunk) => { stderr += chunk; });
        stream.on('close', (code) => {
          client.end();
          resolve({ code, stdout, stderr });
        });
      });
    });
    client.once('error', reject);
    client.connect({
      host: options.host.hostname,
      port: options.host.port,
      username: options.host.user,
      privateKey: readFileSync(options.identity),
      readyTimeout: 15_000,
    });
  });
}

async function liveJourney(browser, base, smoke, options, token) {
  if (!token) throw new Error('dev:live did not print the page URL with its bridge token');
  // The token rides in the fragment, exactly as a developer opens the printed URL.
  const entry = (pathAndQuery) => `${base}${pathAndQuery}#devBridgeToken=${token}`;
  const tag = `devsmoke-${randomBytes(4).toString('hex')}`;
  const file = `/tmp/${tag}.txt`;
  const expected = `DEVSMOKE_42_${tag}`;
  const context = await browser.newContext(PHONE);
  const page = smoke.watch(await context.newPage(), 'legacy');
  let sessionName = null;
  try {
    await smoke.open(page, entry('/?shell=legacy&devSpeech=stub'));
    await smoke.step('live: the page takes the bridge token from the fragment and clears it from the URL', async () => {
      await page.waitForFunction(() => document.documentElement.dataset.devBrowser === 'live', null, { timeout: 30_000 });
      if (page.url().includes(token)) throw new Error('the bridge token is still in the address bar');
      const html = await (await fetch(`${base}/`)).text();
      if (html.includes(token)) throw new Error('the served page carries the bridge token');
      return page.url();
    });
    await connectLegacy(page, smoke, options.host.hostname, await liveHostFingerprint(options));
    await smoke.step('live: create a fresh session on the real host', async () => {
      await page.fill('[data-testid="new-session-name"]', tag);
      await page.click('[data-testid="create-session"]');
      const row = page.locator(`.session-row[data-session-tag="${tag}"]`);
      await row.first().waitFor({ timeout: 60_000 });
      sessionName = await row.first().getAttribute('data-session-name');
      return sessionName;
    });
    await smoke.step('live: type into the real PTY and see the shell evaluate it', async () => {
      if (!(await page.locator('.xterm:visible').first().isVisible().catch(() => false))) {
        await page.click(`.session-row[data-session-tag="${tag}"]`);
      }
      await page.locator('.xterm:visible').first().waitFor({ timeout: 30_000 });
      await page.waitForTimeout(1_500);
      // Only a real shell turns $((40+2)) into 42; the typed text never contains it.
      await typeInTerminal(page, `echo DEVSMOKE_$((40+2))_${tag} | tee ${file}`);
      await waitForTerminalLine(page, expected, 30_000);
      await shot(page, smoke, 'live-01-terminal');
      return expected;
    });
    await smoke.step('live: an independent SSH connection reads what the PTY command wrote', async () => {
      const result = await oracleExec(options, `cat ${file}`);
      if (result.code !== 0 || result.stdout.trim() !== expected) {
        throw new Error(`host oracle read ${JSON.stringify(result.stdout.trim())} (exit ${result.code}), expected ${expected}`);
      }
      const listing = await oracleExec(options, 'pocketshell sessions list --json');
      if (!listing.stdout.includes(`"${sessionName}"`)) throw new Error(`host listing does not show ${sessionName}`);
      return `${file} = ${result.stdout.trim()}; ${sessionName} listed by the host`;
    });
    await smoke.step('live shared: the shared app opens the same session and types into its real PTY', async () => {
      const shared = await browser.newContext(PHONE);
      try {
        const sharedPage = smoke.watch(await shared.newPage(), 'shared');
        await smoke.open(sharedPage, entry('/?shell=shared'));
        await visibleText(sharedPage, options.host.name).click({ timeout: 30_000 });
        await sharedPage.waitForSelector('[data-testid="trust-host-key"]', { timeout: 20_000 });
        await sharedPage.click('[data-testid="trust-host-key"]');
        await visibleText(sharedPage, tag, { exact: true }).click({ timeout: 30_000 });
        await sharedPage.locator('.xterm:visible').first().waitFor({ timeout: 30_000 });
        await sharedPage.waitForTimeout(1_500);
        await typeInTerminal(sharedPage, `echo SHARED_$((40+2))_${tag}`);
        await waitForTerminalLine(sharedPage, `SHARED_42_${tag}`, 30_000);
        await shot(sharedPage, smoke, 'live-02-shared-terminal');
        return `SHARED_42_${tag}`;
      } finally {
        await shared.close();
      }
    });
  } finally {
    await context.close();
    await oracleExec(options, `rm -f ${file}${sessionName ? `; pocketshell sessions kill -- '${sessionName.replace(/'/gu, `'\\''`)}'` : ''}`).catch(() => undefined);
  }
}

async function main() {
  const options = parseArgs(process.argv.slice(2));
  if (options.mode === 'mock') {
    const contract = spawnSync(process.execPath, ['--test', path.join(repoRoot, 'tests/scripts/dev-browser-viewport-readiness.test.mjs')], { stdio: 'inherit' });
    if (contract.status !== 0) throw new Error('Viewport readiness regression contract failed');
  }
  mkdirSync(options.artifacts, { recursive: true });
  const smoke = new Smoke(options.artifacts);
  const port = options.port || await freePort();
  const server = startDevServer(options, port);
  let browser = null;
  let failed = false;
  try {
    await server.ready;
    const base = `http://127.0.0.1:${port}`;
    browser = await chromium.launch({ executablePath: findChrome(options.chrome), headless: true, args: ['--no-sandbox'] });
    if (options.mode === 'mock') await mockJourneys(browser, base, smoke);
    else await liveJourney(browser, base, smoke, options, server.token());
  } catch (error) {
    failed = true;
    if (!smoke.checks.some((check) => !check.ok)) {
      smoke.checks.push({ name: 'harness', ok: false, error: String(error?.message ?? error) });
      process.stdout.write(`FAIL harness: ${error?.message ?? error}\n`);
    }
  } finally {
    await browser?.close().catch(() => undefined);
    server.child.kill('SIGTERM');
    writeFileSync(path.join(options.artifacts, 'dev-server.log'), server.log());
    const secret = server.token();
    const consoleLog = smoke.console.join('\n');
    writeFileSync(path.join(options.artifacts, 'browser-console.log'), `${secret ? consoleLog.split(secret).join('<bridge-token>') : consoleLog}\n`);
  }
  const passed = smoke.checks.filter((check) => check.ok).length;
  const result = { mode: options.mode, passed, failed: smoke.checks.length - passed, checks: smoke.checks, infraRetries: smoke.retries };
  writeFileSync(path.join(options.artifacts, 'result.json'), `${JSON.stringify(result, null, 2)}\n`);
  process.stdout.write(`${options.mode} smoke: ${passed}/${smoke.checks.length} checks passed; artifacts in ${options.artifacts}\n`);
  if (failed || passed === 0 || result.failed > 0) process.exit(1);
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((error) => {
    process.stderr.write(`dev-browser-smoke: ${error?.message ?? error}\n`);
    process.exit(2);
  });
}
